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
package org.apache.flink.agents.plan.actions;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.event.ModelRoutingEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.trace.ExecutionReporter;
import org.apache.flink.agents.api.trace.ExecutionReporters;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.contextmanagement.ContextManager;
import org.apache.flink.agents.plan.routing.ModelRoutingExecutionException;
import org.apache.flink.agents.plan.routing.ModelRoutingExecutor;
import org.apache.flink.agents.plan.routing.ModelRoutingResolver;
import org.apache.flink.agents.plan.routing.ResolvedModelRoute;
import org.apache.flink.agents.plan.tools.bash.BashTool;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.types.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.apache.flink.agents.api.agents.Agent.STRUCTURED_OUTPUT;

/**
 * Built-in action for processing chat request and tool call result.
 *
 * <h2>Model routing overview</h2>
 *
 * <p>When a {@link ChatRequestEvent} names a {@code MODEL_ROUTER} instead of a chat model, the
 * routing layer in {@code org.apache.flink.agents.plan.routing} does five jobs around the normal
 * chat path; this action only resolves the route, runs one round and processes the accepted answer:
 *
 * <ol>
 *   <li><b>Decide</b> — {@link ModelRoutingResolver} runs the router's strategy and normalizes the
 *       result (abstain or non-candidate → default model; a strategy exception → fail).
 *   <li><b>Durably</b> — the strategy runs inside a durable call ({@code "route:<router>"};
 *       per-request uniqueness comes from the store's (key, sequence, event, action) scoping, and
 *       the id must stay deterministic across recovery re-processing), so recovery replays the
 *       persisted decision instead of re-running a possibly non-deterministic strategy. This replay
 *       guarantee requires an action-state store to be configured ({@code
 *       action-state-store.backend}, see {@code ActionStateStoreOptions#BACKEND}); without one —
 *       the default — the decision and the chat call re-execute together on recovery, which is
 *       self-consistent but re-derives the decision.
 *   <li><b>Once per reasoning loop</b> — the selected concrete model is saved in the tool-request
 *       context and reused by tool rounds with no re-routing; {@link ModelRoutingExecutor} keeps
 *       the routing metadata block across the tool loop, keyed by the initial request: the next
 *       round of a tiered request reads its router and hops from it, and the response that
 *       completes the request carries it.
 *   <li><b>Fallback and escalation over retries</b> — {@link ModelRoutingExecutor#execute} tries
 *       the selected model first (with its full retry budget, durable id {@code
 *       "chat:<router>:<candidate>"}), then remaining candidates in declaration order if fallback
 *       is enabled; an answer a quality signal rejects is discarded and the request moves to the
 *       next tier.
 *   <li><b>Observably</b> — a {@link ModelRoutingEvent} records the decision (and further ones for
 *       fallback and escalation outcomes); {@link ModelRoutingExecutor} supplies the {@code
 *       model_routing} extra args stamped on the final response; decision latency feeds {@code
 *       decision_ms} and the {@code routingDecisionLatencyMs} histogram.
 * </ol>
 *
 * <p>A request naming a plain chat model takes the pre-routing path unchanged, including the legacy
 * durable call id {@code "chat"}.
 *
 * <h2>Context management</h2>
 *
 * <p>Before the route of a request is resolved and a model is called, the request's {@link
 * ContextManagementPolicy} is applied to the stored conversation: the policy the {@link
 * ChatRequestEvent} carries, otherwise the agent's default policy from the {@code
 * context-management.*} options. {@link ContextManager} decides what the policy makes of the
 * messages. The router, the selected model and every fallback or escalation candidate are given the
 * same processed messages; the stored conversation is kept complete. A request's own policy is
 * saved in the tool-request context, so the calls that follow a tool round apply it too.
 */
public class ChatModelAction {
    private static final Logger LOG = LoggerFactory.getLogger(ChatModelAction.class);

    private static final String TOOL_CALL_CONTEXT = "_TOOL_CALL_CONTEXT";
    private static final String TOOL_REQUEST_EVENT_CONTEXT = "_TOOL_REQUEST_EVENT_CONTEXT";
    private static final String INITIAL_REQUEST_ID = "initialRequestId";
    private static final String MODEL = "model";
    /** Sensory-memory key for the chat request's user context. Matches the event attribute. */
    private static final String USER_CONTEXT = "user_context";

    /** Tool-request context key for the request's policy. */
    private static final String CONTEXT_MANAGEMENT = "context_management";

    private static final String OUTPUT_SCHEMA = "outputSchema";
    private static final String PROMPT_ARGS = "prompt_args";
    private static final String FINISH_REASON = "finish_reason";
    private static final String TRUNCATED_FINISH_REASON = "length";
    private static final String CONTENT_FILTERED_FINISH_REASON = "content_filter";

    private static final ObjectMapper mapper = new ObjectMapper();

    public static Action getChatModelAction() throws Exception {
        return new Action(
                "chat_model_action",
                new JavaFunction(
                        ChatModelAction.class,
                        "processChatRequestOrToolResponse",
                        new Class[] {Event.class, RunnerContext.class}),
                List.of(ChatRequestEvent.EVENT_TYPE, ToolResponseEvent.EVENT_TYPE));
    }

    /**
     * Appends messages to the stored conversation of a chat request, starting it from {@code
     * initialMessages} when there is none. Returns {@code null} when there is neither.
     */
    @Nullable
    @SuppressWarnings("unchecked")
    private static List<ChatMessage> updateToolCallContext(
            MemoryObject sensoryMem,
            UUID initialRequestId,
            @Nullable List<ChatMessage> initialMessages,
            List<ChatMessage> addedMessages)
            throws Exception {

        Map<UUID, Object> toolCallContext;
        if (sensoryMem.isExist(TOOL_CALL_CONTEXT)) {
            toolCallContext = (Map<UUID, Object>) sensoryMem.get(TOOL_CALL_CONTEXT).getValue();
        } else {
            toolCallContext = new HashMap<>();
        }
        if (!toolCallContext.containsKey(initialRequestId)) {
            if (initialMessages == null) {
                return null;
            }
            toolCallContext.put(initialRequestId, initialMessages);
        }
        List<ChatMessage> messageContext =
                new ArrayList<>((List<ChatMessage>) toolCallContext.get(initialRequestId));

        messageContext.addAll(addedMessages);
        toolCallContext.put(initialRequestId, messageContext);
        sensoryMem.set(TOOL_CALL_CONTEXT, toolCallContext);
        return messageContext;
    }

    @SuppressWarnings("unchecked")
    private static void saveToolRequestEventContext(
            MemoryObject sensoryMem,
            UUID toolRequestEventId,
            UUID initialRequestId,
            String model,
            Map<String, Object> promptArgs,
            Object outputSchema,
            @Nullable Map<String, Object> userContext,
            @Nullable ContextManagementPolicy requestPolicy)
            throws Exception {
        Map<UUID, Object> toolRequestEventContext;
        if (sensoryMem.isExist(TOOL_REQUEST_EVENT_CONTEXT)) {
            toolRequestEventContext =
                    (Map<UUID, Object>) sensoryMem.get(TOOL_REQUEST_EVENT_CONTEXT).getValue();
        } else {
            toolRequestEventContext = new HashMap<>();
        }
        Map<String, Object> context = new HashMap<>();
        context.put(INITIAL_REQUEST_ID, initialRequestId);
        context.put(MODEL, model);
        context.put(PROMPT_ARGS, promptArgs != null ? promptArgs : Collections.emptyMap());
        if (outputSchema != null) {
            context.put(OUTPUT_SCHEMA, outputSchema);
        }
        if (userContext != null) {
            context.put(USER_CONTEXT, userContext);
        }
        if (requestPolicy != null) {
            context.put(CONTEXT_MANAGEMENT, requestPolicy);
        }
        toolRequestEventContext.put(toolRequestEventId, context);
        sensoryMem.set(TOOL_REQUEST_EVENT_CONTEXT, toolRequestEventContext);
    }

    /** Consumes a pending tool request only when it belongs to the responding chat. */
    @Nullable
    @SuppressWarnings("unchecked")
    private static Map<String, Object> getToolRequestEventContext(
            MemoryObject sensoryMem, UUID requestId, UUID initialRequestId) throws Exception {
        if (!sensoryMem.isExist(TOOL_REQUEST_EVENT_CONTEXT)) {
            return null;
        }
        Map<UUID, Object> toolRequestEventContext =
                new HashMap<>(
                        (Map<UUID, Object>) sensoryMem.get(TOOL_REQUEST_EVENT_CONTEXT).getValue());
        Map<String, Object> result = (Map<String, Object>) toolRequestEventContext.get(requestId);
        if (result == null || !initialRequestId.equals(result.get(INITIAL_REQUEST_ID))) {
            return null;
        }
        toolRequestEventContext.remove(requestId);
        sensoryMem.set(TOOL_REQUEST_EVENT_CONTEXT, toolRequestEventContext);
        return result;
    }

    private static void handleToolCalls(
            ChatResult response,
            UUID initialRequestId,
            String model,
            BaseChatModelSetup chatModel,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            Object outputSchema,
            @Nullable Map<String, Object> userContext,
            @Nullable ContextManagementPolicy requestPolicy,
            RunnerContext ctx)
            throws Exception {
        updateToolCallContext(
                ctx.getSensoryMemory(),
                initialRequestId,
                messages,
                Collections.singletonList(response.getMessage()));

        ToolRequestEvent toolRequestEvent =
                new ToolRequestEvent(model, injectBashToolArgs(response.getToolCalls(), chatModel))
                        .withChatRequestId(initialRequestId);

        saveToolRequestEventContext(
                ctx.getSensoryMemory(),
                toolRequestEvent.getId(),
                initialRequestId,
                model,
                promptArgs,
                outputSchema,
                userContext,
                requestPolicy);

        ctx.sendEvent(toolRequestEvent);
    }

    /**
     * Inject framework-controlled args ({@code allowed_commands}, {@code allowed_script_dirs}) into
     * bash tool calls so they remain hidden from the LLM. Mirrors Python {@code
     * _inject_bash_tool_args}.
     */
    @SuppressWarnings("unchecked")
    private static List<ToolCallBlock> injectBashToolArgs(
            List<ToolCallBlock> calls, BaseChatModelSetup chatModel) throws Exception {
        List<String> scriptDirs = new ArrayList<>(chatModel.getAllowedScriptDirs());
        if (chatModel.getSkills() != null
                && !chatModel.getSkills().isEmpty()
                && chatModel.getResourceContext() != null)
            scriptDirs.addAll(chatModel.getResourceContext().getSkillDirs(chatModel.getSkills()));
        List<ToolCallBlock> result = new ArrayList<>();
        for (ToolCallBlock call : calls) {
            if (!BashTool.TOOL_NAME.equals(call.getName())) {
                result.add(call);
                continue;
            }
            Map<String, Object> input = new HashMap<>(call.getInput());
            input.put("allowed_commands", new ArrayList<>(chatModel.getAllowedCommands()));
            input.put("allowed_script_dirs", scriptDirs);
            result.add(
                    new ToolCallBlock(call.getCallId(), call.getName(), input, call.getMetadata()));
        }
        return result;
    }

    static String cleanLlmResponse(String rawResponse) {
        String trimmed = rawResponse.trim();
        if (trimmed.startsWith("```")) {
            return trimmed.replaceAll("(?s)^```(?:json)?\\s*(.*?)\\s*```$", "$1");
        }
        return trimmed;
    }

    @SuppressWarnings("unchecked")
    static Object generateStructuredOutput(ChatResult response, Object outputSchema)
            throws JsonProcessingException {
        String output = response.getText();
        output = cleanLlmResponse(output);
        Object structuredOutput;
        if (outputSchema instanceof Class) {
            structuredOutput = mapper.readValue(String.valueOf(output), (Class<?>) outputSchema);
        } else if (outputSchema instanceof OutputSchema) {
            RowTypeInfo info = ((OutputSchema) outputSchema).getSchema();
            Map<String, Object> fields = mapper.readValue(String.valueOf(output), Map.class);
            if (fields == null) {
                // A bare JSON null parses but carries no fields: a parse failure like any other.
                throw MismatchedInputException.from(
                        (JsonParser) null, Map.class, "JSON null where an object was expected");
            }
            structuredOutput = Row.withNames();
            for (String name : info.getFieldNames()) {
                if (!fields.containsKey(name)) {
                    // A missing field is a parse failure, so a tiered route can escalate on it.
                    throw MismatchedInputException.from(
                            (JsonParser) null,
                            Map.class,
                            String.format(
                                    "Model output is missing field '%s' required by the output schema.",
                                    name));
                }
                ((Row) structuredOutput).setField(name, fields.get(name));
            }
        } else {
            throw new RuntimeException(
                    String.format("Unsupported output schema %s.", outputSchema));
        }
        return structuredOutput;
    }

    private static boolean handleHardLimitExceeded(
            UUID requestId,
            @Nullable String reason,
            @Nullable Map<String, Object> userContext,
            RunnerContext ctx)
            throws Exception {
        if (reason == null || ReActLoopBudgetUtils.isSoftLimit(ctx.getSensoryMemory(), requestId))
            return false;
        sendFailure(requestId, new IllegalStateException(reason), userContext, ctx);
        return true;
    }

    /**
     * The messages a model is sent for the stored {@code messages} of a request: its own policy,
     * otherwise the agent's default policy, applied to them.
     */
    private static List<ChatMessage> manageContext(
            List<ChatMessage> messages,
            @Nullable ContextManagementPolicy requestPolicy,
            RunnerContext ctx) {
        return ContextManager.apply(
                messages,
                requestPolicy != null
                        ? requestPolicy
                        : ContextManager.defaultPolicy(ctx.getConfig()));
    }

    /**
     * @param messages the stored conversation of the request
     * @param sentMessages what {@link #manageContext} made of {@code messages}
     */
    private static void chat(
            UUID initialRequestId,
            ResolvedModelRoute route,
            List<ChatMessage> messages,
            List<ChatMessage> sentMessages,
            Map<String, Object> promptArgs,
            @Nullable Object outputSchema,
            @Nullable Map<String, Object> userContext,
            @Nullable ContextManagementPolicy requestPolicy,
            RunnerContext ctx,
            @Nullable String reason)
            throws Exception {
        // The routing layer owns the attempts: the strategy's pick, fallback after a failure,
        // escalation after a rejected answer, and the routing events and metrics. This action
        // processes the one answer it accepted.
        ModelRoutingExecutor.Result routed;
        try {
            routed =
                    ModelRoutingExecutor.execute(
                            initialRequestId,
                            route,
                            sentMessages,
                            promptArgs,
                            outputSchema,
                            ctx,
                            reason);
        } catch (ModelRoutingExecutionException e) {
            sendFailure(
                    initialRequestId,
                    reason == null
                            ? e.error
                            : new IllegalStateException(
                                    "Soft finalization failed: "
                                            + e.error.getMessage()
                                            + " (budget reason: "
                                            + reason
                                            + ")",
                                    e.error),
                    userContext,
                    ctx);
            return;
        }
        ChatModelInvoker.ChatAttemptResult result = routed.attempt;
        if (!Objects.requireNonNull(result.response).getToolCalls().isEmpty()) {
            // The routing block goes on the response that completes the request. Until then it
            // is kept for the tool loop: the next round of a tiered request reads its router and
            // hops from it.
            ModelRoutingExecutor.saveRoutingMetadata(ctx.getSensoryMemory(), routed);
            handleToolCalls(
                    result.response,
                    initialRequestId,
                    result.model,
                    result.chatModel,
                    messages,
                    promptArgs,
                    outputSchema,
                    userContext,
                    requestPolicy,
                    ctx);
            return;
        }
        Map<String, Object> routingMetadata =
                ModelRoutingExecutor.getAndClearRoutingMetadata(ctx.getSensoryMemory(), routed);
        ChatRetryStats.Totals retries =
                ChatRetryStats.totals(ctx.getSensoryMemory(), initialRequestId);
        clearRequestContext(ctx.getSensoryMemory(), initialRequestId);
        ChatResponseEvent completed =
                ChatResponseEvent.success(initialRequestId, result.response)
                        .withRetryCount(retries.retryCount)
                        .withTotalRetryWaitMs(retries.retryWaitMs)
                        .withUserContext(userContext)
                        .withStructuredOutput(result.structuredOutput);
        if (routingMetadata != null) {
            completed.withRoutingMetadata(routingMetadata);
        }
        ctx.sendEvent(completed);
    }

    private static void sendFailure(
            UUID requestId,
            Exception error,
            @Nullable Map<String, Object> userContext,
            RunnerContext ctx)
            throws Exception {
        LOG.warn("Chat request {} failed", requestId, error);
        ChatRetryStats.Totals retries = ChatRetryStats.totals(ctx.getSensoryMemory(), requestId);
        clearRequestContext(ctx.getSensoryMemory(), requestId);
        ctx.sendEvent(
                ChatResponseEvent.failed(requestId, ChatModelInvoker.errorText(error))
                        .withRetryCount(retries.retryCount)
                        .withTotalRetryWaitMs(retries.retryWaitMs)
                        .withUserContext(userContext));
    }

    /** Clears the request's tool-call, budget, routing and retry state. */
    @SuppressWarnings("unchecked")
    private static void clearRequestContext(MemoryObject memory, UUID requestId) throws Exception {
        for (String key : List.of(TOOL_CALL_CONTEXT, ReActLoopBudgetUtils.LOOP_BUDGET_CONTEXT)) {
            if (memory.isExist(key)) {
                Map<UUID, Object> context =
                        new HashMap<>((Map<UUID, Object>) memory.get(key).getValue());
                if (context.remove(requestId) != null) memory.set(key, context);
            }
        }
        ModelRoutingExecutor.clearRoutingMetadata(memory, requestId);
        ChatRetryStats.clear(memory, requestId);
    }

    /**
     * Rejects a response the provider did not finish emitting. Evaluated once per chat response,
     * before it is dispatched as text, structured output, or tool calls. A finish reason reporting
     * the content as cut off by the token budget or withheld by content filtering raises {@link
     * IllegalStateException}; any other reason, and an absent one, are accepted.
     */
    static void rejectIncompleteResponse(ChatResult response) {
        String finishReason = response.getFinishReason();
        if (TRUNCATED_FINISH_REASON.equals(finishReason)) {
            throw new IllegalStateException(
                    String.format(
                            "ChatModel response is truncated (finish_reason='%s'): it"
                                    + " exhausted the completion token budget before the model"
                                    + " finished, so the content is incomplete. Raise the"
                                    + " model's max output tokens, or ask for a smaller output.",
                            finishReason));
        }
        if (CONTENT_FILTERED_FINISH_REASON.equals(finishReason)) {
            throw new IllegalStateException(
                    String.format(
                            "ChatModel response was withheld by the provider's content"
                                    + " filter (finish_reason='%s'), so the content is"
                                    + " incomplete. Adjust the prompt or the provider's content"
                                    + " filtering configuration.",
                            finishReason));
        }
    }

    static Object generateStructuredOutputWithReport(
            RunnerContext ctx, ChatResult response, Object outputSchema) throws Exception {
        String executionId =
                ExecutionReporters.started(
                        ctx, ExecutionReporter.EntityTypes.PARSER, STRUCTURED_OUTPUT);
        try {
            Object structuredResponse = generateStructuredOutput(response, outputSchema);
            ExecutionReporters.succeeded(
                    ctx, executionId, ExecutionReporter.EntityTypes.PARSER, STRUCTURED_OUTPUT);
            return structuredResponse;
        } catch (Throwable e) {
            throw reportFailedAndPropagate(
                    ctx,
                    executionId,
                    ExecutionReporter.EntityTypes.PARSER,
                    STRUCTURED_OUTPUT,
                    null,
                    e,
                    ExecutionReporter.ProblemCategories.MODEL_OUTPUT_PARSE_ERROR);
        }
    }

    private static void processChatRequest(ChatRequestEvent event, RunnerContext ctx)
            throws Exception {
        // Read first: an attribute that is not a policy fails before the request starts.
        ContextManagementPolicy requestPolicy = event.getContextManagement();
        ReActLoopBudgetUtils.initialize(ctx, event);
        String reason = ReActLoopBudgetUtils.tryStartTurn(ctx, event.getId());
        if (handleHardLimitExceeded(event.getId(), reason, event.getUserContext(), ctx)) return;
        // Applied before routing: the router decides on what the model will be sent.
        List<ChatMessage> sentMessages = manageContext(event.getMessages(), requestPolicy, ctx);
        ResolvedModelRoute selection;
        try {
            selection =
                    ModelRoutingResolver.resolve(
                            event.getId(),
                            event.getModel(),
                            sentMessages,
                            event.getPromptArgs(),
                            ctx);
        } catch (ModelRoutingResolver.RoutingFailure e) {
            sendFailure(event.getId(), e, event.getUserContext(), ctx);
            return;
        }
        chat(
                event.getId(),
                selection,
                event.getMessages(),
                sentMessages,
                event.getPromptArgs(),
                event.getOutputSchema(),
                event.getUserContext(),
                requestPolicy,
                ctx,
                reason);
    }

    @SuppressWarnings("unchecked")
    private static void processToolResponse(ToolResponseEvent event, RunnerContext ctx)
            throws Exception {
        UUID initialRequestId = event.getChatRequestId();
        if (initialRequestId == null) {
            // An application sent the tool request directly, so there is no chat to continue.
            return;
        }
        MemoryObject sensoryMem = ctx.getSensoryMemory();

        List<ChatMessage> toolResponseMessages = new ArrayList<>();
        for (Map.Entry<String, ToolResponse> entry : event.getResponses().entrySet()) {
            toolResponseMessages.add(
                    ChatMessage.tool(entry.getValue().toResultBlock(entry.getKey())));
        }

        Map<String, Object> context =
                getToolRequestEventContext(sensoryMem, event.getRequestId(), initialRequestId);
        List<ChatMessage> messages =
                context == null
                        ? null
                        : updateToolCallContext(
                                sensoryMem, initialRequestId, null, toolResponseMessages);
        if (messages == null) {
            throw new IllegalStateException(
                    String.format(
                            "Missing chat context for tool request %s of chat request %s.",
                            event.getRequestId(), initialRequestId));
        }

        String model = (String) context.get(MODEL);
        Map<String, Object> promptArgs =
                (Map<String, Object>) context.getOrDefault(PROMPT_ARGS, Map.of());
        Object outputSchema = context.get(OUTPUT_SCHEMA);
        Map<String, Object> userContext = (Map<String, Object>) context.get(USER_CONTEXT);
        ContextManagementPolicy requestPolicy =
                (ContextManagementPolicy) context.get(CONTEXT_MANAGEMENT);

        String reason = ReActLoopBudgetUtils.tryStartTurn(ctx, initialRequestId);
        if (handleHardLimitExceeded(initialRequestId, reason, userContext, ctx)) return;
        List<ChatMessage> sentMessages = manageContext(messages, requestPolicy, ctx);
        // Tool rounds reuse the already-selected concrete model (no re-routing). If the initial
        // request was routed, its metadata block waits where the routing layer saved it and is
        // attached when this loop produces its final response. A tiered request keeps its
        // escalation policy, so a weak round can still move it up a tier.
        chat(
                initialRequestId,
                ModelRoutingExecutor.resolveRouteAfterToolCalls(
                        sensoryMem, initialRequestId, model, ctx),
                messages,
                sentMessages,
                promptArgs,
                outputSchema,
                userContext,
                requestPolicy,
                ctx,
                reason);
    }

    /**
     * Built-in action for processing chat request and tool call result.
     *
     * <p>This action will listen {@link ChatRequestEvent} and send {@link ChatResponseEvent}. If
     * there are tool calls in chat model response, it will send {@link ToolRequestEvent} and
     * feedback the correspond {@link ToolResponseEvent} to chat model.
     *
     * <p>A {@link ToolResponseEvent} without a chat request ID answers a tool request that an
     * application sent directly, and is ignored.
     *
     * @param event Event this action listened, must be {@link ChatRequestEvent} or {@link
     *     ToolResponseEvent}
     * @param ctx The runner context this action executed in.
     */
    public static void processChatRequestOrToolResponse(Event event, RunnerContext ctx)
            throws Exception {
        MemoryObject sensoryMem = ctx.getSensoryMemory();
        // Built-in events reach an action as their concrete subclass: the runtime restores them at
        // the JSON boundary (Event.fromJson) and passes in-process events by reference, so each
        // type-string check below guarantees the corresponding cast.
        if (ChatRequestEvent.EVENT_TYPE.equals(event.getType())) {
            processChatRequest((ChatRequestEvent) event, ctx);
        } else if (ToolResponseEvent.EVENT_TYPE.equals(event.getType())) {
            processToolResponse((ToolResponseEvent) event, ctx);
        } else {
            throw new RuntimeException(String.format("Unexpected type event %s", event));
        }
    }

    /**
     * Reports the failure of a call made within the current Action, then always throws the original
     * failure. The Exception return type exists so callers must {@code throw} the result and cannot
     * fall through.
     */
    static Exception reportFailedAndPropagate(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            @Nullable Map<String, Object> entityMetadata,
            Throwable error,
            String problemCategory)
            throws Exception {
        if (entityMetadata == null) {
            ExecutionReporters.failed(
                    ctx, executionId, entityType, entityName, error, problemCategory);
        } else {
            ExecutionReporters.failed(
                    ctx,
                    executionId,
                    entityType,
                    entityName,
                    entityMetadata,
                    error,
                    problemCategory);
        }
        if (error instanceof Error) {
            throw (Error) error;
        }
        if (error instanceof Exception) {
            throw (Exception) error;
        }
        throw new RuntimeException(error);
    }
}
