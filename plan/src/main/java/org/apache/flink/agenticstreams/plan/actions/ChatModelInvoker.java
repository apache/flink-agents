/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.flink.agenticstreams.plan.actions;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.exc.InvalidDefinitionException;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.agents.OutputSchemaRenderer;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.hooks.CallRejectedException;
import org.apache.flink.agenticstreams.api.hooks.ChatCallArguments;
import org.apache.flink.agenticstreams.api.hooks.ChatCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.HookExecutionException;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporters;
import org.apache.flink.agenticstreams.api.trace.LLMExecutionMetadataKeys;
import org.apache.flink.agenticstreams.plan.chat.ChatRuntimeContext;
import org.apache.flink.agenticstreams.plan.chat.ChatToolResolver;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.agenticstreams.plan.routing.EscalationEvaluator;
import org.apache.flink.agenticstreams.plan.routing.ModelRoutingExecutionException;
import org.apache.flink.agenticstreams.plan.routing.ModelRoutingResolver;
import org.apache.flink.agenticstreams.plan.utils.CancellationUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.apache.flink.agenticstreams.plan.actions.Utils.supportAsync;

/**
 * Invokes one concrete chat model with the engine's durable-call and retry machinery. One call =
 * one candidate attempt: success returns a {@link ChatAttemptResult}; failure (including an
 * unresolvable model resource) surfaces as {@link ChatAttemptFailed} so the caller's fallback loop
 * sees every attempt uniformly.
 */
public final class ChatModelInvoker {

    private static final Logger LOG = LoggerFactory.getLogger(ChatModelInvoker.class);

    /**
     * Leads the schema-carrying call's only message, followed by the answer to convert. The schema
     * travels in the request itself, so this says what to do with the answer rather than restating
     * the shape.
     */
    private static final String FINALIZE_DIRECTIVE =
            "Convert the response below into the required structured output format."
                    + " Preserve its meaning and do not add or infer any new information.\n\n"
                    + "Response:\n";

    private ChatModelInvoker() {}

    private static String schemaInstruction(Object schema, boolean nativeSchema) {
        String prefix =
                nativeSchema
                        ? "The final response must include the information for every required field"
                                + " of the following schema. Schema: "
                        : "The final response should be json format, and match the schema ";
        return prefix + OutputSchemaRenderer.render(schema);
    }

    public enum FailureKind {
        SCHEMA_RENDER,

        PROVIDER,
        REJECTED,
        HOOK
    }

    /** Actual consumption survives a post-hook failure. A cache hit has no provider call. */
    public static final class ProviderCallStats {
        public String model;
        public TokenUsage usage;

        public ProviderCallStats() {}

        ProviderCallStats(ChatResult response) {
            model = response.getModel();
            usage = response.getUsage();
        }
    }

    /** Continuation for a native conversion. Never journal a setup, tool or hook instance. */
    public static final class PendingFinalization {
        // Only post-hooks need the application messages after conversion.
        @Nullable public List<ChatMessage> messages;
        @Nullable public String modelName;
        public Map<String, Object> modelParams = Map.of();

        public PendingFinalization() {}

        PendingFinalization(ChatCallArguments args, boolean hasPostHooks) {
            messages = hasPostHooks ? args.getMessages() : null;
            modelName = args.getModelName();
            modelParams = args.getModelParams();
        }

        ChatCallRequest restore(String setup, List<String> tools, Object schema) {
            return ChatCallRequest.of(
                    setup,
                    ChatCallArguments.builder(messages)
                            .setModelName(modelName)
                            .setModelParams(modelParams)
                            .setToolNames(tools)
                            .build(),
                    schema,
                    true);
        }
    }

    /** First durable result. Tool instances and the output schema stay out of the journal. */
    public static final class PreHookOutcome {
        @Nullable public List<ChatMessage> renderedMessages;
        @Nullable public String modelName;
        public List<String> toolNames;
        public List<ChatMessage> messages;
        public Map<String, Object> modelParams;
        @Nullable public InvocationOutcome completed;

        ChatCallRequest request(String setup, Object schema, boolean closing) {
            return ChatCallRequest.of(
                    setup,
                    ChatCallArguments.builder(messages)
                            .setModelName(modelName)
                            .setModelParams(modelParams)
                            .setToolNames(toolNames)
                            .build(),
                    schema,
                    !closing);
        }
    }

    /** One durable call, including ordinary failures and any unfinished model attempt. */
    public static final class InvocationOutcome {
        public ChatResult response;
        public String error;
        public FailureKind failureKind;
        @Nullable public List<ChatMessage> renderedMessages;
        @Nullable public PendingFinalization pendingFinalization;
        @Nullable public ProviderCallStats providerCallStats;

        public InvocationOutcome() {}

        InvocationOutcome(ChatResult response, String error) {
            this.response = response;
            this.error = error;
            if (error != null) {
                failureKind = FailureKind.PROVIDER;
            }
            if (response != null) {
                providerCallStats = new ProviderCallStats(response);
            }
        }

        InvocationOutcome failed(Exception cause) throws Exception {
            UncapturableException.rethrowIfPresent(cause);
            CancellationUtils.rethrowIfCancellation(cause);
            response = null;
            pendingFinalization = null;
            if (cause instanceof CallRejectedException || cause instanceof HookExecutionException) {
                failureKind =
                        cause instanceof CallRejectedException
                                ? FailureKind.REJECTED
                                : FailureKind.HOOK;
                error = appendCauses(cause, String.valueOf(cause.getMessage()));
            } else {
                failureKind = FailureKind.PROVIDER;
                error = errorText(cause);
            }
            return this;
        }

        private Exception failure() {
            if (failureKind == FailureKind.REJECTED) {
                return new CallRejectedException(error);
            }
            if (failureKind == FailureKind.HOOK) {
                return new HookExecutionException(error, null);
            }
            return new InvocationFailure(
                    error == null ? "ChatModel returned a null response." : error);
        }
    }

    /**
     * Carries a durable-execution failure (persistence or recovery) past the attempt's retry
     * handling, unconverted: never a request failure.
     */
    public static final class DurableExecutionFailure extends Exception {
        public final Exception failure;

        DurableExecutionFailure(Exception failure) {
            super(failure);
            this.failure = failure;
        }
    }

    /**
     * The answer could not be shaped into the request's output schema: its text does not parse
     * against the schema, or the finalizing call for a native schema failed or came back
     * incomplete. {@link #finalized} is the finalizing call's response when it answered, for token
     * accounting; {@link #cause} is the failure as the direct path reports it.
     */
    public static final class OutputSchemaFailure extends Exception {
        public final Exception cause;
        @Nullable public final ChatResult finalized;

        OutputSchemaFailure(Exception cause, @Nullable ChatResult finalized) {
            super(cause);
            this.cause = cause;
            this.finalized = finalized;
        }
    }

    /** Text already formatted at the provider boundary; do not add a wrapper type to it. */
    public static final class InvocationFailure extends Exception {
        public InvocationFailure(String error) {
            super(error);
        }
    }

    public static String errorText(Exception error) {
        while ((error instanceof java.lang.reflect.InvocationTargetException
                        || error instanceof java.util.concurrent.ExecutionException
                        || error instanceof java.util.concurrent.CompletionException)
                && error.getCause() instanceof Exception) {
            error = (Exception) error.getCause();
        }
        String message =
                error instanceof InvocationFailure
                                || error instanceof ModelRoutingResolver.RoutingFailure
                        ? error.getMessage()
                        : error.getClass().getName() + ": " + String.valueOf(error.getMessage());
        return appendCauses(error, message);
    }

    private static String appendCauses(Exception error, String message) {
        // Traverse the full cause chain so that deeply nested exceptions — such as
        // a RuntimeException wrapping an SDK transport error wrapping a
        // SocketTimeoutException — carry every layer's type and message. Once
        // persisted as text in an InvocationOutcome the original exception object
        // is no longer recoverable, so the chain must be captured here.
        Throwable cause = error.getCause();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(error);
        while (cause != null && visited.add(cause)) {
            String causeMessage =
                    cause instanceof InvocationFailure
                                    || cause instanceof ModelRoutingResolver.RoutingFailure
                            ? cause.getMessage()
                            : cause.getClass().getName()
                                    + ": "
                                    + String.valueOf(cause.getMessage());
            if (!causeMessage.isEmpty() && !message.contains(causeMessage)) {
                message += " [caused by: " + causeMessage + "]";
            }
            cause = cause.getCause();
        }
        return message;
    }

    public static final class ChatAttemptResult {
        public final String model;
        public final BaseChatModelSetup chatModel;
        public final ChatResult response;
        public Object structuredOutput;
        public final int retryCount;
        public final long totalRetryWaitMs;
        /** Null means the setup's configured tools apply. An empty selection forbids all tools. */
        @Nullable public List<String> effectiveToolNames;

        @Nullable private PendingFinalization pendingFinalization;

        /**
         * A gated attempt's messages with its prompt rendered, recorded with its outcome for the
         * quality gate; null for any other attempt.
         */
        @Nullable public List<ChatMessage> renderedMessages;

        ChatAttemptResult(
                String model,
                BaseChatModelSetup chatModel,
                ChatResult response,
                int retryCount,
                long totalRetryWaitMs) {
            this.model = model;
            this.chatModel = chatModel;
            this.response = response;
            this.retryCount = retryCount;
            this.totalRetryWaitMs = totalRetryWaitMs;
        }

        public boolean hasPendingFinalization() {
            return pendingFinalization != null;
        }
    }

    public static final class ChatAttemptFailed extends Exception {
        public final String model;
        public final BaseChatModelSetup chatModel;
        public final Exception error;
        public final int retryCount;
        public final long totalRetryWaitMs;

        public ChatAttemptFailed(
                String model,
                BaseChatModelSetup chatModel,
                Exception error,
                int retryCount,
                long totalRetryWaitMs) {
            super(error);
            this.model = model;
            this.chatModel = chatModel;
            this.error = error;
            this.retryCount = retryCount;
            this.totalRetryWaitMs = totalRetryWaitMs;
        }
    }

    /** The request-level retry budget. */
    public static int configuredRetries(RunnerContext ctx) {
        return Math.max(ctx.getConfig().get(AgentExecutionOptions.MODEL_MAX_RETRIES), 0);
    }

    /**
     * The request-level retry backoff in whole milliseconds, with negative values treated as zero.
     */
    public static long configuredRetryWaitMillis(RunnerContext ctx) {
        Duration interval = ctx.getConfig().get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL);
        return interval.isNegative() ? 0L : interval.toMillis();
    }

    public static ChatAttemptResult chatWithRetries(
            UUID initialRequestId,
            String model,
            String durableCallId,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            @Nullable Object outputSchema,
            RunnerContext ctx,
            int numRetries,
            long retryWaitMillis)
            throws ChatAttemptFailed, Exception {
        return chatWithRetries(
                initialRequestId,
                model,
                durableCallId,
                messages,
                promptArgs,
                outputSchema,
                false,
                ctx,
                numRetries,
                retryWaitMillis,
                false);
    }

    /**
     * A gated candidate defers schema conversion and validation to {@link #applyOutputSchema}. A
     * closing turn sends no tools and carries a native schema on the initial call.
     */
    public static ChatAttemptResult chatWithRetries(
            UUID initialRequestId,
            String model,
            String durableCallId,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            @Nullable Object outputSchema,
            boolean deferOutputSchema,
            RunnerContext ctx,
            int numRetries,
            long retryWaitMillis,
            boolean finalTurn)
            throws Exception {
        return invokeWithRetries(
                initialRequestId,
                model,
                durableCallId,
                messages,
                promptArgs,
                outputSchema,
                deferOutputSchema,
                ctx,
                numRetries,
                retryWaitMillis,
                finalTurn,
                true);
    }

    /** The router's internal judge consumes its own instructions and is not a chat candidate. */
    public static ChatAttemptResult chatForJudge(
            UUID requestId,
            String model,
            String durableCallId,
            List<ChatMessage> messages,
            RunnerContext ctx,
            int numRetries,
            long retryWaitMillis)
            throws Exception {
        return invokeWithRetries(
                requestId,
                model,
                durableCallId,
                messages,
                Map.of(),
                null,
                false,
                ctx,
                numRetries,
                retryWaitMillis,
                false,
                false);
    }

    private static ChatAttemptResult invokeWithRetries(
            UUID initialRequestId,
            String model,
            String durableCallId,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            @Nullable Object outputSchema,
            boolean deferOutputSchema,
            RunnerContext ctx,
            int numRetries,
            long retryWaitMillis,
            boolean finalTurn,
            boolean applyHooks)
            throws Exception {
        BaseChatModelSetup chatModel;
        ChatHookChain hooks;
        try {
            chatModel = (BaseChatModelSetup) ctx.getResource(model, ResourceType.CHAT_MODEL);
            hooks = applyHooks ? ChatHookChain.resolve(ctx, model) : ChatHookChain.EMPTY;
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted() || CancellationUtils.isCancellation(e)) {
                if (CancellationUtils.isInterruption(e)) {
                    Thread.currentThread().interrupt();
                }
                throw e;
            }
            // An unresolvable candidate (e.g. a typo in the router's candidate list) counts as
            // that candidate failing, so the fallback loop sees
            // it like any other attempt failure instead of it escaping chat() raw and discarding
            // the previous candidate's real error.
            throw new ChatAttemptFailed(model, null, e, 0, 0);
        }
        // Hooks can select a different model and parameters on each attempt.
        boolean nativeSchema;
        try {
            nativeSchema =
                    hooks.isEmpty()
                            && outputSchema != null
                            && chatModel.willApplyNativeStructuredOutput(outputSchema);
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted() || CancellationUtils.isCancellation(e)) {
                if (CancellationUtils.isInterruption(e)) {
                    Thread.currentThread().interrupt();
                }
                throw e;
            }
            // A schema this candidate can never carry is the candidate failing, so the fallback
            // loop sees it like any other attempt failure.
            throw new ChatAttemptFailed(model, chatModel, e, 0, 0);
        }
        FlinkAgentsMetricGroup requestMetricGroup = ctx.getActionMetricGroup();

        boolean chatAsync = chatAsync(ctx, chatModel);

        int actualRetryCount = 0;
        long totalWaitTimeMs = 0;
        ChatResult response;

        String callId = finalTurn ? durableCallId + ":final" : durableCallId;
        for (int attempt = 0; attempt < numRetries + 1; attempt++) {
            // A retry gets a new position in the journal. Recovery reuses the effective request.
            PreHookOutcome pre;
            if (hooks.isEmpty()) {
                pre = null;
            } else {
                pre =
                        execute(
                                ctx,
                                chatAsync,
                                callId + ":pre",
                                PreHookOutcome.class,
                                () ->
                                        runPreHooks(
                                                model,
                                                chatModel,
                                                hooks,
                                                messages,
                                                promptArgs,
                                                outputSchema,
                                                deferOutputSchema,
                                                finalTurn));
            }
            Map<String, Object> llmMetadata =
                    llmMetadata(
                            pre != null && pre.modelName != null
                                    ? pre.modelName
                                    : chatModel.getModel());
            String executionId =
                    ExecutionReporters.started(
                            ctx, ExecutionReporter.EntityTypes.LLM, model, llmMetadata);
            // Keep persistence and recovery failures outside the request-failure catch.
            InvocationOutcome outcome;
            if (pre == null) {
                outcome =
                        execute(
                                ctx,
                                chatAsync,
                                callId,
                                InvocationOutcome.class,
                                () -> {
                                    try {
                                        return invokePrepared(
                                                chatModel,
                                                messages,
                                                promptArgs,
                                                deferOutputSchema,
                                                finalTurn,
                                                outputSchema,
                                                nativeSchema);
                                    } catch (Exception e) {
                                        return new InvocationOutcome().failed(e);
                                    }
                                });
            } else if (pre.completed != null) {
                outcome = pre.completed;
            } else {
                Callable<DurableCallable<InvocationOutcome>> prepare =
                        () ->
                                prepareChat(
                                        (ChatRuntimeContext) ctx,
                                        callId,
                                        model,
                                        chatModel,
                                        hooks,
                                        pre,
                                        outputSchema,
                                        deferOutputSchema,
                                        finalTurn);
                outcome = executePrepared(ctx, chatAsync, callId, prepare);
            }
            if (outcome.failureKind == FailureKind.SCHEMA_RENDER) {
                IllegalArgumentException error = new IllegalArgumentException(outcome.error);
                ExecutionReporters.failed(
                        ctx,
                        executionId,
                        ExecutionReporter.EntityTypes.LLM,
                        model,
                        llmMetadata,
                        error,
                        ExecutionReporter.ProblemCategories.MODEL_CALL_FAILED);
                throw new ModelRoutingExecutionException(error);
            }
            accountUsage(ctx, initialRequestId, outcome);
            try {
                response =
                        acceptModelResponse(
                                ctx,
                                executionId,
                                model,
                                llmMetadata,
                                chatModel,
                                outcome,
                                requestMetricGroup);
                // A truncated response consumed its full token budget, so the token metrics
                // above are recorded before this rejects and abandons the response.
                ChatModelAction.rejectIncompleteResponse(response);
                ChatAttemptResult result =
                        new ChatAttemptResult(
                                model, chatModel, response, actualRetryCount, totalWaitTimeMs);
                result.renderedMessages =
                        pre == null ? outcome.renderedMessages : pre.renderedMessages;
                result.pendingFinalization =
                        nativeSchema && !finalTurn && isFinalAnswer(response, deferOutputSchema)
                                ? new PendingFinalization()
                                : outcome.pendingFinalization;
                result.effectiveToolNames = pre == null ? null : pre.toolNames;
                if (outputSchema != null && !deferOutputSchema) {
                    result =
                            withOutputSchema(
                                    result,
                                    outputSchema,
                                    durableCallId,
                                    ctx,
                                    chatAsync,
                                    requestMetricGroup,
                                    initialRequestId);
                }
                return result;
            } catch (DurableExecutionFailure e) {
                throw e.failure;
            } catch (InterruptedException e) {
                // A cancellation signal, not a model failure: restore the interrupt status and
                // propagate immediately so task shutdown isn't delayed by retry backoff or an
                // extra model call, regardless of the configured retry budget.
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception caught) {
                // The schema step wraps an answer it could not shape; here the cause is retried
                // and reported as it always was.
                Exception e =
                        caught instanceof OutputSchemaFailure
                                ? ((OutputSchemaFailure) caught).cause
                                : caught;
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Chat execution interrupted");
                }
                if (CancellationUtils.isCancellation(e)) {
                    if (CancellationUtils.isInterruption(e)) {
                        Thread.currentThread().interrupt();
                    }
                    throw e;
                }
                if (caught instanceof InvalidDefinitionException) {
                    // Another answer cannot fix the request's target type.
                    ChatRetryStats.recordAttempt(
                            ctx, initialRequestId, model, actualRetryCount, totalWaitTimeMs);
                    throw new ModelRoutingExecutionException(caught);
                }
                UncapturableException.rethrowIfPresent(e);
                if (e instanceof HookExecutionException || e instanceof CallRejectedException) {
                    throw new ChatAttemptFailed(
                            model, chatModel, e, actualRetryCount, totalWaitTimeMs);
                }
                if (attempt < numRetries) {
                    actualRetryCount = attempt + 1;
                    long waitMillis = Math.multiplyExact(retryWaitMillis, 1L << attempt);
                    LOG.warn(
                            "Chat request {} failed with error: {}, retrying {} / {}, waiting {} ms.",
                            initialRequestId,
                            e,
                            actualRetryCount,
                            numRetries,
                            waitMillis);
                    if (waitMillis > 0) {
                        try {
                            Thread.sleep(waitMillis);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw ie;
                        }
                        totalWaitTimeMs += waitMillis;
                    }
                    continue;
                }
                throw new ChatAttemptFailed(model, chatModel, e, actualRetryCount, totalWaitTimeMs);
            }
        }
        throw new IllegalStateException("Unreachable chat retry state.");
    }

    private static Map<String, Object> modelParams(
            String modelName, Map<String, Object> modelParams) {
        Map<String, Object> params = ChatHookChain.copyParams(modelParams);
        if (modelName != null) {
            params.put("model", modelName);
        }
        return params;
    }

    private static <T> DurableCallable<T> durable(String id, Class<T> type, Callable<T> call) {
        return new DurableCallable<>() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Class<T> getResultClass() {
                return type;
            }

            @Override
            public T call() throws Exception {
                return call.call();
            }
        };
    }

    private static <T> T execute(
            RunnerContext ctx, boolean async, String id, Class<T> type, Callable<T> invocation)
            throws Exception {
        DurableCallable<T> call = durable(id, type, invocation);
        try {
            return async ? ctx.durableExecuteAsync(call).await() : ctx.durableExecute(call);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    private static PreHookOutcome runPreHooks(
            String name,
            BaseChatModelSetup setup,
            ChatHookChain hooks,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            Object schema,
            boolean gated,
            boolean closing)
            throws Exception {
        PreHookOutcome pre = new PreHookOutcome();
        try {
            List<ChatMessage> rendered = setup.renderPrompt(messages, promptArgs);
            pre.renderedMessages = gated ? rendered : null;
            ChatCallArguments initial =
                    ChatCallArguments.builder(rendered)
                            .setModelName(setup.getModel())
                            .setToolNames(closing ? List.of() : setup.getToolNames())
                            .build();
            ChatHookContext context =
                    hooks.runPre(ChatCallRequest.of(name, initial, schema, !closing));
            ChatCallRequest request = context.getRequest();
            ChatCallArguments args = request.getArguments();
            pre.modelName = args.getModelName();
            pre.toolNames = args.getToolNames();
            Map<String, Object> params = ChatHookChain.copyParams(args.getModelParams());
            ChatResult cached = context.getResult();
            if (cached != null) {
                pre.completed = new InvocationOutcome();
                pre.completed.response = hooks.runPost(request, cached);
            } else {
                pre.messages = args.getMessages();
                pre.modelParams = params;
            }
        } catch (Exception e) {
            pre.completed = new InvocationOutcome().failed(e);
        }
        return pre;
    }

    private static InvocationOutcome executePrepared(
            RunnerContext ctx,
            boolean async,
            String id,
            Callable<DurableCallable<InvocationOutcome>> prepare)
            throws Exception {
        if (!async) {
            return execute(ctx, false, id, InvocationOutcome.class, () -> prepare.call().call());
        }
        try {
            return ((ChatRuntimeContext) ctx)
                    .durableExecuteAsync(id, InvocationOutcome.class, prepare)
                    .await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    private static DurableCallable<InvocationOutcome> prepareChat(
            ChatRuntimeContext runtime,
            String id,
            String name,
            BaseChatModelSetup setup,
            ChatHookChain hooks,
            PreHookOutcome pre,
            Object schema,
            boolean gated,
            boolean closing)
            throws Exception {
        ChatToolResolver resolver;
        List<Tool> tools;
        try {
            resolver = runtime.getChatToolResolver();
            resolver.validateAdditions(closing ? List.of() : setup.getToolNames(), pre.toolNames);
            tools = resolver.prepare(setup, pre.toolNames);
        } catch (Exception e) {
            // Tool initialization failures follow the ordinary candidate retry policy.
            InvocationOutcome failure = new InvocationOutcome().failed(e);
            return durable(id, InvocationOutcome.class, () -> failure);
        }
        return durable(
                id,
                InvocationOutcome.class,
                () -> {
                    InvocationOutcome outcome = new InvocationOutcome();
                    try {
                        return callProvider(
                                outcome,
                                setup,
                                hooks,
                                resolver,
                                tools,
                                pre.request(name, schema, closing),
                                gated,
                                closing);
                    } catch (Exception e) {
                        return outcome.failed(e);
                    }
                });
    }

    private static InvocationOutcome callProvider(
            InvocationOutcome outcome,
            BaseChatModelSetup setup,
            ChatHookChain hooks,
            ChatToolResolver resolver,
            List<Tool> tools,
            ChatCallRequest request,
            boolean gated,
            boolean closing)
            throws Exception {
        ChatCallArguments args = request.getArguments();
        Object schema = request.getOutputSchema();
        List<String> selected = args.getToolNames();
        Map<String, Object> params = modelParams(args.getModelName(), args.getModelParams());
        boolean nativeSchema =
                schema != null && setup.willApplyNativeStructuredOutput(schema, params);
        String instruction = null;
        if (schema != null) {
            try {
                instruction = schemaInstruction(schema, nativeSchema);
            } catch (IllegalArgumentException e) {
                return schemaRenderFailure(e);
            }
        }
        boolean hasPostHooks = !hooks.getPostHooks().isEmpty();
        if (hasPostHooks) {
            request = ChatHookChain.snapshot(request);
        }
        List<ChatMessage> prepared = new ArrayList<>(args.getMessages());
        boolean foreign = setup instanceof PythonChatModelSetup;
        if (!foreign) {
            prepared =
                    setup.injectSystemInstructions(
                            prepared, instruction, selected.contains(Skills.LOAD_SKILL_TOOL));
        }
        if (closing) {
            prepared.add(closingInstruction());
        }
        ChatResult result =
                foreign
                        ? ((PythonChatModelSetup) setup)
                                .chatWithToolNames(
                                        prepared,
                                        selected,
                                        params,
                                        instruction,
                                        resolver.getPythonAdapter())
                        : setup.chat(
                                ChatRequest.builder()
                                        .messages(prepared)
                                        .promptArgs(null)
                                        .tools(tools)
                                        .modelParams(params)
                                        .outputSchema(closing && nativeSchema ? schema : null)
                                        .build());
        if (result == null) {
            return outcome;
        }
        outcome.providerCallStats = new ProviderCallStats(result);
        if (nativeSchema && !closing && isFinalAnswer(result, gated)) {
            outcome.pendingFinalization =
                    new PendingFinalization(request.getArguments(), hasPostHooks);
            outcome.response = result;
            return outcome;
        }
        return postProcess(outcome, hooks, request, result);
    }

    private static boolean isFinalAnswer(ChatResult response, boolean gated) {
        return response.getToolCalls().isEmpty()
                && (!gated || EscalationEvaluator.hasContent(response));
    }

    private static ChatMessage closingInstruction() {
        return ChatMessage.user(
                "Give your final answer now using the information already available. Do not call tools.");
    }

    private static InvocationOutcome postProcess(
            InvocationOutcome outcome,
            ChatHookChain hooks,
            ChatCallRequest request,
            ChatResult result)
            throws Exception {
        try {
            outcome.response = hooks.runPost(request, result);
            return outcome;
        } catch (Exception e) {
            return outcome.failed(e);
        }
    }

    private static void accountUsage(RunnerContext ctx, UUID requestId, InvocationOutcome outcome)
            throws Exception {
        if (outcome.providerCallStats != null) {
            ReActLoopBudgetUtils.updateTokenUsage(
                    ctx.getSensoryMemory(), requestId, outcome.providerCallStats.usage);
        }
    }

    private static InvocationOutcome schemaRenderFailure(IllegalArgumentException error)
            throws Exception {
        CancellationUtils.rethrowIfCancellation(error);
        InvocationOutcome outcome = new InvocationOutcome();
        outcome.failureKind = FailureKind.SCHEMA_RENDER;
        outcome.error = error.getMessage();
        return outcome;
    }

    private static InvocationOutcome invokePrepared(
            BaseChatModelSetup chatModel,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            boolean recordRendered,
            boolean finalTurn,
            @Nullable Object outputSchema,
            boolean nativeSchema)
            throws Exception {
        boolean preRender = recordRendered || finalTurn;
        List<ChatMessage> rendered =
                preRender
                        ? chatModel.renderPrompt(new ArrayList<>(messages), promptArgs)
                        : messages;
        ChatRequest.Builder request =
                ChatRequest.builder().promptArgs(preRender ? null : promptArgs);
        if (outputSchema != null) {
            try {
                request.schemaInstruction(schemaInstruction(outputSchema, nativeSchema));
            } catch (IllegalArgumentException e) {
                return schemaRenderFailure(e);
            }
        }
        List<ChatMessage> input = rendered;
        if (finalTurn) {
            input = new ArrayList<>(rendered);
            input.add(closingInstruction());
            request.tools(List.of()).outputSchema(nativeSchema ? outputSchema : null);
        }
        ChatResult response = chatModel.chat(request.messages(input).build());
        InvocationOutcome outcome = new InvocationOutcome(response, null);
        outcome.renderedMessages = recordRendered ? rendered : null;
        return outcome;
    }

    /**
     * Applies the deferred schema before quality signals run. A native schema requires a finalizing
     * call before parsing, unless the closing turn already carried it. Tool calls pass through
     * unchanged.
     *
     * @throws OutputSchemaFailure when the answer could not be shaped: the finalizing call failed
     *     or came back incomplete, or the text does not parse against the schema
     * @throws DurableExecutionFailure when the finalizing call could not be persisted or replayed
     * @throws Exception any other failure, which is not the answer's fault (an unsupported schema
     *     type, a reporting failure)
     */
    public static ChatAttemptResult applyOutputSchema(
            ChatAttemptResult attempt,
            Object outputSchema,
            String durableCallId,
            RunnerContext ctx,
            UUID requestId)
            throws Exception {
        BaseChatModelSetup chatModel = Objects.requireNonNull(attempt.chatModel, "chatModel");
        return withOutputSchema(
                attempt,
                outputSchema,
                durableCallId,
                ctx,
                chatAsync(ctx, chatModel),
                ctx.getActionMetricGroup(),
                requestId);
    }

    /** The schema step of a final answer; an answer that carries tool calls is returned as is. */
    private static ChatAttemptResult withOutputSchema(
            ChatAttemptResult attempt,
            Object outputSchema,
            String durableCallId,
            RunnerContext ctx,
            boolean chatAsync,
            @Nullable FlinkAgentsMetricGroup requestMetricGroup,
            UUID requestId)
            throws Exception {
        ChatResult response = attempt.response;
        if (!response.getToolCalls().isEmpty()) {
            return attempt;
        }
        ChatResult finalized = null;
        if (attempt.hasPendingFinalization()) {
            try {
                // Use only the answer text to avoid provider-specific response fields.
                finalized =
                        finalizeResponse(
                                attempt,
                                durableCallId,
                                List.of(ChatMessage.user(FINALIZE_DIRECTIVE + response.getText())),
                                outputSchema,
                                ctx,
                                chatAsync,
                                requestMetricGroup,
                                requestId);
                // A truncated conversion consumed its token budget; its metrics are recorded
                // before this rejects it.
                ChatModelAction.rejectIncompleteResponse(finalized);
            } catch (InvocationFailure | IllegalStateException e) {
                // The finalizing call failed, answered nothing, or came back incomplete: the
                // answer was not shaped. Anything else (a durable, reporting or cancellation
                // failure) propagates as the caller has always handled it.
                throw new OutputSchemaFailure(e, finalized);
            }
            response = finalized;
        }
        ChatAttemptResult result =
                new ChatAttemptResult(
                        attempt.model,
                        attempt.chatModel,
                        response,
                        attempt.retryCount,
                        attempt.totalRetryWaitMs);
        result.effectiveToolNames = attempt.effectiveToolNames;
        result.renderedMessages = attempt.renderedMessages;
        if (!response.getToolCalls().isEmpty()) {
            return result;
        }
        try {
            result.structuredOutput =
                    ChatModelAction.generateStructuredOutputWithReport(ctx, response, outputSchema);
        } catch (InvalidDefinitionException e) {
            // The schema itself cannot be deserialized into: not the answer's fault.
            throw e;
        } catch (JsonProcessingException e) {
            // The text does not parse against the schema: the answer was not shaped. Any other
            // failure (an unsupported schema type, a reporting failure) is not the answer's fault.
            throw new OutputSchemaFailure(e, finalized);
        }
        return result;
    }

    /** Chat calls run asynchronously when configured, except for a Python setup that cannot. */
    private static boolean chatAsync(RunnerContext ctx, BaseChatModelSetup chatModel) {
        boolean chatAsync = ctx.getConfig().get(AgentExecutionOptions.CHAT_ASYNC);
        if ((chatModel instanceof PythonChatModelSetup) && !supportAsync()) {
            return false;
        }
        return chatAsync;
    }

    private static Map<String, Object> llmMetadata(@Nullable String modelName) {
        return modelName == null ? Map.of() : Map.of(LLMExecutionMetadataKeys.MODEL, modelName);
    }

    /** Converts an answer without tools under its own durable ID and LLM span. */
    private static ChatResult finalizeResponse(
            ChatAttemptResult attempt,
            String durableCallId,
            List<ChatMessage> finalizeMessages,
            @Nullable Object outputSchema,
            RunnerContext ctx,
            boolean chatAsync,
            @Nullable FlinkAgentsMetricGroup requestMetricGroup,
            UUID requestId)
            throws Exception {
        BaseChatModelSetup chatModel = attempt.chatModel;
        String model = attempt.model;
        PendingFinalization pending = Objects.requireNonNull(attempt.pendingFinalization);
        Map<String, Object> llmMetadata =
                llmMetadata(pending.modelName != null ? pending.modelName : chatModel.getModel());
        ChatHookChain hooks =
                pending.messages == null ? ChatHookChain.EMPTY : ChatHookChain.resolve(ctx, model);
        DurableCallable<InvocationOutcome> callable =
                durable(
                        durableCallId + ":final",
                        InvocationOutcome.class,
                        () -> {
                            try {
                                ChatCallRequest request =
                                        pending.messages == null
                                                ? null
                                                : pending.restore(
                                                        model,
                                                        attempt.effectiveToolNames,
                                                        outputSchema);
                                ChatResult result =
                                        chatModel.chat(
                                                ChatRequest.builder()
                                                        .messages(finalizeMessages)
                                                        .promptArgs(null)
                                                        .tools(List.of())
                                                        .modelParams(
                                                                modelParams(
                                                                        pending.modelName,
                                                                        pending.modelParams))
                                                        .outputSchema(outputSchema)
                                                        .build());
                                InvocationOutcome outcome = new InvocationOutcome(result, null);
                                if (request != null && result != null) {
                                    return postProcess(outcome, hooks, request, result);
                                }
                                return outcome;
                            } catch (Exception e) {
                                return new InvocationOutcome().failed(e);
                            }
                        });

        String executionId =
                ExecutionReporters.started(
                        ctx, ExecutionReporter.EntityTypes.LLM, model, llmMetadata);
        InvocationOutcome outcome;
        try {
            outcome =
                    chatAsync
                            ? ctx.durableExecuteAsync(callable).await()
                            : ctx.durableExecute(callable);
            accountUsage(ctx, requestId, outcome);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            // Persistence and recovery failures are not request failures, as for the loop call.
            throw new DurableExecutionFailure(e);
        }
        return acceptModelResponse(
                ctx, executionId, model, llmMetadata, chatModel, outcome, requestMetricGroup);
    }

    private static ChatResult acceptModelResponse(
            RunnerContext ctx,
            String executionId,
            String model,
            Map<String, Object> llmMetadata,
            BaseChatModelSetup chatModel,
            InvocationOutcome outcome,
            @Nullable FlinkAgentsMetricGroup requestMetricGroup)
            throws Exception {
        ProviderCallStats stats = outcome.providerCallStats;
        TokenUsage responseUsage = stats == null ? null : stats.usage;
        Long prompt = responseUsage == null ? null : responseUsage.getPromptTokens();
        Long completion = responseUsage == null ? null : responseUsage.getCompletionTokens();
        Map<String, Object> usage = new HashMap<>();
        if (prompt != null) {
            usage.put("promptTokens", prompt);
        }
        if (completion != null) {
            usage.put("completionTokens", completion);
        }
        Map<String, Object> metadata = new HashMap<>(llmMetadata);
        if (!usage.isEmpty()) {
            metadata.put(LLMExecutionMetadataKeys.USAGE, usage);
        }
        if (stats != null
                && stats.model != null
                && requestMetricGroup != null
                && prompt != null
                && completion != null) {
            chatModel.recordTokenMetrics(requestMetricGroup, stats.model, prompt, completion);
        }
        if (outcome.error != null || outcome.response == null) {
            throw ChatModelAction.reportFailedAndPropagate(
                    ctx,
                    executionId,
                    ExecutionReporter.EntityTypes.LLM,
                    model,
                    metadata,
                    outcome.failure(),
                    ExecutionReporter.ProblemCategories.MODEL_CALL_FAILED);
        }
        ExecutionReporters.succeeded(
                ctx, executionId, ExecutionReporter.EntityTypes.LLM, model, metadata);
        return outcome.response;
    }
}
