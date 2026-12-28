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

package org.apache.flink.agenticstreams.plan.routing;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.model.routing.Escalation;
import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporters;
import org.apache.flink.agenticstreams.api.trace.ModelRouterExecutionMetadataKeys;
import org.apache.flink.agenticstreams.plan.actions.ChatModelInvoker;
import org.apache.flink.agenticstreams.plan.actions.ChatRetryStats;
import org.apache.flink.agenticstreams.plan.utils.CancellationUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Executes one model round of a routed chat request: the attempts over the route's candidates until
 * an answer is accepted. The strategy's pick goes first. An attempt that fails after its retries
 * falls back to the next candidate the router allows; an answer a quality signal rejects is
 * discarded, before any of its tool calls runs, and the conversation goes to the next untried tier,
 * where the request then stays. The {@code model_router} execution reports and the {@code
 * model_routing} block are produced here. {@code ChatModelAction} resolves the route, runs the
 * round and processes the accepted answer; it never sees the individual attempts.
 *
 * <p>The block is attached once, to the final response. {@code ChatModelAction} decides what the
 * accepted answer means and calls back: when the answer starts or continues a tool loop, {@link
 * #saveRoutingMetadata} keeps the block in sensory memory, keyed by the initial request id; when it
 * completes the request, {@link #getAndClearRoutingMetadata} hands the block back. The saved block
 * is also what a tool round is routed from: {@link #resolveRouteAfterToolCalls} reads the router
 * and the hops already taken from it, so a tiered request keeps its escalation policy and folds its
 * new hops into the block. {@link RoutingMetadata} assembles and stores the block; {@link
 * ResolvedModelRoute} carries the route.
 */
public final class ModelRoutingExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(ModelRoutingExecutor.class);

    private ModelRoutingExecutor() {}

    /** What a round produced: the accepted attempt and the routing block as of that round. */
    public static final class Result {

        /** The initial request the round belongs to; the routing block is saved under it. */
        public final UUID requestId;

        /** The attempt whose answer was accepted: model, response and retry statistics. */
        public final ChatModelInvoker.ChatAttemptResult attempt;

        /**
         * The {@code model_routing} block as of this round, or null when the round has none of its
         * own: a request that never went through a router, or a tool round of a request whose
         * router declares no tiers, for which the block saved by the initial round stands.
         */
        @Nullable public final Map<String, Object> routingMetadata;

        Result(
                UUID requestId,
                ChatModelInvoker.ChatAttemptResult attempt,
                @Nullable Map<String, Object> routingMetadata) {
            this.requestId = requestId;
            this.attempt = attempt;
            this.routingMetadata = routingMetadata;
        }
    }

    /**
     * Runs one round over the route's candidates.
     *
     * @throws ModelRoutingExecutionException when every reachable candidate failed, when a quality
     *     signal could not judge the round, or when every tier answered and was rejected; the
     *     request's saved block has been removed when it is thrown
     */
    public static Result execute(
            UUID requestId,
            ResolvedModelRoute route,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            @Nullable Object outputSchema,
            RunnerContext ctx)
            throws Exception {
        return execute(requestId, route, messages, promptArgs, outputSchema, ctx, null);
    }

    public static Result execute(
            UUID requestId,
            ResolvedModelRoute route,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            @Nullable Object outputSchema,
            RunnerContext ctx,
            @Nullable String budgetReason)
            throws Exception {
        boolean budgetExhausted = budgetReason != null;
        List<ChatMessage> invocationMessages = new ArrayList<>(messages);
        if (budgetExhausted)
            invocationMessages.add(
                    ChatMessage.user(
                            "Give your final answer now using the information already available. Do not call tools."));
        int numRetries = ChatModelInvoker.configuredRetries(ctx);
        long retryWaitMillis = ChatModelInvoker.configuredRetryWaitMillis(ctx);

        List<String> triedModels = new ArrayList<>();
        List<Map<String, Object>> escalationHistory = new ArrayList<>();
        long escalatedTokens = 0L;
        int escalations = route.getEscalationsSoFar();
        Deque<String> pending = new ArrayDeque<>(route.getCandidateAttemptOrder());
        // viaFallback: the candidate about to run was reached because the previous one failed
        // (drives the fallback trace record); fallbackAttempted: any failure fell through this
        // round.
        boolean viaFallback = false;
        boolean fallbackAttempted = false;
        String lastFailedModel = null;
        Exception lastError = null;
        Optional<Escalation> policy = route.getEscalation();
        Map<String, Object> saved =
                !route.isRouter() && policy.isPresent()
                        ? RoutingMetadata.peek(ctx.getSensoryMemory(), requestId)
                        : null;
        Set<String> attempted = RoutingMetadata.attemptedModels(saved);
        // A tool round resumes on the accepted model, even though it answered before.
        attempted.remove(route.getSelectedModel());
        while (!pending.isEmpty()) {
            String candidate = pending.pollFirst();
            if (!attempted.add(candidate)) {
                continue;
            }
            triedModels.add(candidate);
            if (route.isRouter() && viaFallback) {
                reportFallback(requestId, route, candidate, lastFailedModel, ctx);
            }
            // On a tier whose answer can still be rejected, the output schema is applied after the
            // gate: the checks and the signals judge the answer the model wrote, and an answer the
            // tier cannot shape into the schema is a rejection, not a failed attempt. The schema's
            // feasibility is still settled before the call, so a schema the candidate can never
            // carry stays a failed attempt. Without an eligible upgrade, the attempt applies
            // the schema with its normal retries, as a direct request does.
            Optional<String> nextTier =
                    policy.isPresent()
                            ? EscalationEvaluator.nextUntriedTier(
                                    policy.get(), candidate, escalations, attempted)
                            : Optional.empty();
            boolean gated = nextTier.isPresent();
            long schemaDiscarded = 0L;
            try {
                ChatModelInvoker.ChatAttemptResult result =
                        ChatModelInvoker.chatWithRetries(
                                requestId,
                                candidate,
                                route.durableChatCallId(candidate),
                                invocationMessages,
                                promptArgs,
                                outputSchema,
                                gated,
                                ctx,
                                numRetries,
                                retryWaitMillis,
                                budgetExhausted);
                ChatRetryStats.recordAttempt(
                        ctx, requestId, result.model, result.retryCount, result.totalRetryWaitMs);

                if (budgetExhausted && !result.response.getToolCalls().isEmpty()) {
                    throw new ModelRoutingExecutionException(
                            new IllegalStateException(
                                    "Soft finalization returned tool calls (budget reason: "
                                            + budgetReason
                                            + ")"));
                }

                // Quality gate: when an upgrade is available, an answer that fails a structural
                // check or a declared signal is discarded before any of its tool calls runs, and
                // the conversation so far goes to the next untried tier.
                Optional<EscalationDecision> escalate = Optional.empty();
                String evalStart = null;
                boolean fromOutputSchema = false;
                if (gated) {
                    evalStart = Instant.now().toString();
                    try {
                        escalate =
                                EscalationEvaluator.evaluate(
                                        policy.get(),
                                        requestId,
                                        route.getRequestedModel(),
                                        candidate,
                                        nextTier.get(),
                                        messages,
                                        promptArgs,
                                        result,
                                        ctx);
                    } catch (ModelRoutingResolver.RoutingFailure e) {
                        reportEscalationFailure(requestId, route, candidate, evalStart, e, ctx);
                        // A signal that cannot judge the round (verifier out of retries, custom
                        // signal threw) fails the logical request, like a failed routing decision.
                        throw new ModelRoutingExecutionException(e);
                    }
                }
                if (escalate.isEmpty() && gated && outputSchema != null) {
                    try {
                        result =
                                ChatModelInvoker.applyOutputSchema(
                                        result,
                                        outputSchema,
                                        route.durableChatCallId(candidate),
                                        ctx,
                                        requestId);
                    } catch (ChatModelInvoker.DurableExecutionFailure e) {
                        // A persistence or recovery failure is not a request failure.
                        throw e.failure;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw e;
                    } catch (ChatModelInvoker.OutputSchemaFailure e) {
                        // A cancellation the parser wrapped, or an interrupted thread, is not a
                        // rejection.
                        CancellationUtils.rethrowIfCancellation(e.cause);
                        // The answer could not be shaped: a structural rejection. A finalizing
                        // call that answered before the rejection is discarded with it.
                        schemaDiscarded = discardedTokens(e.finalized);
                        fromOutputSchema = true;
                        escalate =
                                Optional.of(
                                        EscalationEvaluator.outputSchemaRejected(
                                                candidate, nextTier.get(), e.cause));
                    } catch (Exception e) {
                        // Not the answer's fault (an unsupported schema type, a setup error): it
                        // would recur on every tier, so the request fails, as it does when a
                        // signal cannot judge the round.
                        CancellationUtils.rethrowIfCancellation(e);
                        throw new ModelRoutingExecutionException(e);
                    }
                }
                if (escalate.isPresent()) {
                    EscalationDecision decision = escalate.get();
                    escalations++;
                    long discarded = discardedTokens(result.response) + schemaDiscarded;
                    escalatedTokens += discarded;
                    escalationHistory.add(buildEscalationRecord(decision, discarded));
                    String escEnd = Instant.now().toString();
                    String escStart = fromOutputSchema ? escEnd : evalStart;
                    reportEscalation(requestId, route, decision, discarded, escStart, escEnd, ctx);
                    LOG.info(
                            "Chat request {} escalated from '{}' to '{}' on router '{}' ({}: {})",
                            requestId,
                            decision.fromTier,
                            decision.toTier,
                            route.getRequestedModel(),
                            decision.signal,
                            decision.reason);
                    pending.remove(decision.toTier);
                    pending.addFirst(decision.toTier);
                    viaFallback = false;
                    continue;
                }

                // The block of a routed initial round is built here; a tool round of a tiered
                // request folds its hops into the block the initial round saved.
                Map<String, Object> routingMetadata = null;
                if (route.isRouter()) {
                    routingMetadata =
                            RoutingMetadata.build(
                                    route,
                                    result.model,
                                    triedModels,
                                    fallbackAttempted,
                                    escalationHistory,
                                    escalatedTokens);
                } else if (saved != null) {
                    routingMetadata =
                            RoutingMetadata.mergeEscalations(
                                    saved, result.model, escalationHistory, escalatedTokens);
                }
                return new Result(requestId, result, routingMetadata);
            } catch (ChatModelInvoker.ChatAttemptFailed e) {
                ChatRetryStats.recordAttempt(
                        ctx, requestId, e.model, e.retryCount, e.totalRetryWaitMs);
                // Keep every candidate's failure: chain the previous error into the new one so
                // exhaustion surfaces A's and B's errors as suppressed of C's, not just C's.
                if (lastError != null && lastError != e.error) {
                    e.error.addSuppressed(lastError);
                }
                lastError = e.error;
                lastFailedModel = e.model;
                viaFallback = true;
                fallbackAttempted = true;
                LOG.debug(
                        "Chat request {} failed for model {} with error: {}. The input chat"
                                + " messages are {}.",
                        requestId,
                        e.model,
                        e.error.toString(),
                        messages);
            }
        }

        if (route.isRouter() && triedModels.size() > 1) {
            LOG.warn(
                    "Chat request {} exhausted all candidates {} of router '{}'; last error: {}.",
                    requestId,
                    triedModels,
                    route.getRequestedModel(),
                    lastError == null ? null : lastError.toString());
        }
        throw new ModelRoutingExecutionException(
                lastError != null
                        ? lastError
                        : new IllegalStateException(
                                "Every escalation tier of router '"
                                        + route.getRequestedModel()
                                        + "' answered and was rejected by the quality policy,"
                                        + " and no candidate is left to answer."));
    }

    /** Clears routing state when a request ends. */
    public static void clearRoutingMetadata(MemoryObject memory, UUID requestId) throws Exception {
        RoutingMetadata.take(memory, requestId);
    }

    /**
     * The accepted answer starts or continues a tool loop: keeps the round's block for the final
     * response instead of stamping it on intermediate messages and copying it through every tool
     * round. A round without a block of its own leaves the saved one in place.
     */
    public static void saveRoutingMetadata(MemoryObject sensoryMemory, Result result)
            throws Exception {
        if (result.routingMetadata != null) {
            RoutingMetadata.save(sensoryMemory, result.requestId, result.routingMetadata);
        }
    }

    /**
     * The accepted answer completes the request: the block to attach to the response, or null when
     * the request never went through a router. Removes whatever the request had saved.
     */
    @Nullable
    public static Map<String, Object> getAndClearRoutingMetadata(
            MemoryObject sensoryMemory, Result result) throws Exception {
        Map<String, Object> ofThisRound = result.routingMetadata;
        Map<String, Object> saved = RoutingMetadata.take(sensoryMemory, result.requestId);
        return ofThisRound != null ? ofThisRound : saved;
    }

    /**
     * The route of a tool round: the already-selected model, with the router's escalation policy
     * still in force when the initial request was routed through a tiered router. Tool rounds never
     * re-route and never fall back; the policy is the one thing that can still move the request.
     * The router's name and the hops already taken are read from the block the earlier round saved;
     * a request with no saved block continues as a direct one.
     */
    public static ResolvedModelRoute resolveRouteAfterToolCalls(
            MemoryObject sensoryMemory, UUID requestId, String model, RunnerContext ctx)
            throws Exception {
        Map<String, Object> saved = RoutingMetadata.peek(sensoryMemory, requestId);
        String router = RoutingMetadata.routerOf(saved);
        if (router == null || !ctx.hasResource(router, ResourceType.MODEL_ROUTER)) {
            return ResolvedModelRoute.direct(model);
        }
        ModelRouter resolved = (ModelRouter) ctx.getResource(router, ResourceType.MODEL_ROUTER);
        if (resolved.getEscalation().isEmpty()) {
            return ResolvedModelRoute.direct(model);
        }
        return ResolvedModelRoute.continued(
                router,
                model,
                resolved.getCandidateNames(),
                resolved.isFallbackEnabled(),
                resolved.getEscalation().get(),
                RoutingMetadata.recordedEscalations(saved));
    }

    /** Prompt plus completion tokens of a discarded attempt, 0 when the provider reported none. */
    private static long discardedTokens(@Nullable ChatResult response) {
        TokenUsage usage = response == null ? null : response.getUsage();
        if (usage == null) {
            return 0L;
        }
        long prompt = usage.getPromptTokens() == null ? 0L : usage.getPromptTokens();
        long completion = usage.getCompletionTokens() == null ? 0L : usage.getCompletionTokens();
        return prompt + completion;
    }

    /** One entry of the block's {@code escalations} list: the hop a decision caused. */
    private static Map<String, Object> buildEscalationRecord(
            EscalationDecision decision, long discardedTokens) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("from", decision.fromTier);
        record.put("to", decision.toTier);
        record.put("signal", decision.signal);
        record.put("reason", decision.reason);
        if (decision.score != null) {
            record.put("score", decision.score);
        }
        record.put("discarded_tokens", discardedTokens);
        return record;
    }

    private static void reportFallback(
            UUID requestId,
            ResolvedModelRoute route,
            String candidate,
            String failedModel,
            RunnerContext ctx) {
        String now = Instant.now().toString();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ModelRouterExecutionMetadataKeys.REQUEST_ID, requestId.toString());
        metadata.put(
                ModelRouterExecutionMetadataKeys.CANDIDATES,
                new ArrayList<>(route.getCandidates()));
        metadata.put(ModelRouterExecutionMetadataKeys.SELECTED_MODEL, candidate);
        metadata.put(
                ModelRouterExecutionMetadataKeys.DECISION_SOURCE,
                ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK);
        metadata.put(ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED, route.isFallbackEnabled());
        metadata.put(ModelRouterExecutionMetadataKeys.FALLBACK_FROM, failedModel);
        metadata.put(
                ModelRouterExecutionMetadataKeys.REASON,
                String.format("fallback after model '%s' failed", failedModel));
        if (!route.getMetadata().isEmpty()) {
            metadata.put(
                    ModelRouterExecutionMetadataKeys.METADATA,
                    new LinkedHashMap<>(route.getMetadata()));
        }
        String executionId =
                ExecutionReporters.startedAt(
                        ctx,
                        ExecutionReporter.EntityTypes.MODEL_ROUTER,
                        route.getRequestedModel(),
                        metadata,
                        now);
        ExecutionReporters.succeededAt(
                ctx,
                executionId,
                ExecutionReporter.EntityTypes.MODEL_ROUTER,
                route.getRequestedModel(),
                metadata,
                now);
    }

    private static void reportEscalation(
            UUID requestId,
            ResolvedModelRoute route,
            EscalationDecision decision,
            long discardedTokens,
            String startedAt,
            String finishedAt,
            RunnerContext ctx) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ModelRouterExecutionMetadataKeys.REQUEST_ID, requestId.toString());
        metadata.put(
                ModelRouterExecutionMetadataKeys.CANDIDATES,
                new ArrayList<>(route.getCandidates()));
        metadata.put(ModelRouterExecutionMetadataKeys.SELECTED_MODEL, decision.toTier);
        metadata.put(
                ModelRouterExecutionMetadataKeys.DECISION_SOURCE,
                ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION);
        metadata.put(ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED, route.isFallbackEnabled());
        metadata.put(ModelRouterExecutionMetadataKeys.ESCALATED_FROM, decision.fromTier);
        metadata.put(ModelRouterExecutionMetadataKeys.SIGNAL, decision.signal);
        metadata.put(ModelRouterExecutionMetadataKeys.DISCARDED_TOKENS, discardedTokens);
        if (decision.reason != null) {
            metadata.put(ModelRouterExecutionMetadataKeys.REASON, decision.reason);
        }
        if (decision.score != null) {
            metadata.put(ModelRouterExecutionMetadataKeys.SCORE, decision.score);
        }
        String executionId =
                ExecutionReporters.startedAt(
                        ctx,
                        ExecutionReporter.EntityTypes.MODEL_ROUTER,
                        route.getRequestedModel(),
                        metadata,
                        startedAt);
        ExecutionReporters.succeededAt(
                ctx,
                executionId,
                ExecutionReporter.EntityTypes.MODEL_ROUTER,
                route.getRequestedModel(),
                metadata,
                finishedAt);
    }

    private static void reportEscalationFailure(
            UUID requestId,
            ResolvedModelRoute route,
            String candidate,
            String startedAt,
            Throwable error,
            RunnerContext ctx) {
        String finishedAt = Instant.now().toString();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ModelRouterExecutionMetadataKeys.REQUEST_ID, requestId.toString());
        metadata.put(
                ModelRouterExecutionMetadataKeys.CANDIDATES,
                new ArrayList<>(route.getCandidates()));
        metadata.put(
                ModelRouterExecutionMetadataKeys.DECISION_SOURCE,
                ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION);
        metadata.put(ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED, route.isFallbackEnabled());
        metadata.put(ModelRouterExecutionMetadataKeys.ESCALATED_FROM, candidate);
        String executionId =
                ExecutionReporters.startedAt(
                        ctx,
                        ExecutionReporter.EntityTypes.MODEL_ROUTER,
                        route.getRequestedModel(),
                        metadata,
                        startedAt);
        ExecutionReporters.failedAt(
                ctx,
                executionId,
                ExecutionReporter.EntityTypes.MODEL_ROUTER,
                route.getRequestedModel(),
                metadata,
                error,
                ExecutionReporter.ProblemCategories.MODEL_ROUTING_FAILED,
                finishedAt);
    }
}
