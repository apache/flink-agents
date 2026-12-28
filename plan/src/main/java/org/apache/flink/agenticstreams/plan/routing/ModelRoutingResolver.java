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
import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingContext;
import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingDecision;
import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingStrategy;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporters;
import org.apache.flink.agenticstreams.api.trace.ModelRouterExecutionMetadataKeys;
import org.apache.flink.agenticstreams.plan.actions.ChatModelInvoker;
import org.apache.flink.agenticstreams.plan.utils.CancellationUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Resolves a chat request's target into a {@link ResolvedModelRoute}: if {@code model} names a
 * {@link ModelRouter}, resolves the {@link RoutingExecutor} for the declared strategy type (via
 * {@link RoutingExecutors} — the resolver itself has no type-based dispatch), runs it, persists the
 * decision under the durable {@code "route:<router>"} boundary, reports the {@code model_router}
 * execution lifecycle, and normalizes the decision; otherwise returns the direct route.
 *
 * <p>The durable boundary is owned here, not by the executors: every decision — rules, custom,
 * judge — is persisted by this class, so replay determinism is a property of the substrate rather
 * than a per-executor discipline. Executors without durable sub-calls run <i>inside</i> the
 * persistence callable (never re-invoked on replay); an executor that issues its own flat durable
 * calls ({@link RoutingExecutor#usesDurableExecutionInternally()}) runs <i>before</i> it, because
 * the durable substrate replays a flat, order-matched call sequence and cannot nest (see the
 * sequencing contract on {@link RoutingExecutor}).
 */
public final class ModelRoutingResolver {

    /** The durable-call id for the persisted routing decision — ONE definition for all paths. */
    private static String routeCallId(String model) {
        return "route:" + model;
    }

    /**
     * Decision-metadata key naming the model a strategy selected outside the router's candidates
     * when that selection was normalized to abstain.
     */
    public static final String REJECTED_MODEL_KEY = "rejected_model";

    /** Decision-metadata key carrying the strategy's own reason for a rejected selection. */
    public static final String REJECTED_REASON_KEY = "rejected_reason";

    private ModelRoutingResolver() {}

    /** An ordinary routing failure captured at the strategy boundary. */
    public static final class RoutingFailure extends RuntimeException {
        public RoutingFailure(String message) {
            super(message);
        }
    }

    public static final class RoutingOutcome {
        public RoutingDecision decision;
        public String error;

        public RoutingOutcome() {}

        RoutingDecision unwrap() {
            if (error != null) {
                throw new RoutingFailure(error);
            }
            return decision;
        }
    }

    private static RoutingFailure failure(Exception e) throws Exception {
        CancellationUtils.rethrowIfCancellation(e);
        return new RoutingFailure(ChatModelInvoker.errorText(e));
    }

    /**
     * If {@code model} names a {@link ModelRouter}, execute its declared strategy (persisted under
     * the durable {@code "route"} call so the decision replays deterministically on recovery),
     * normalize the result (abstain or non-candidate -> default model), report the {@code
     * model_router} execution lifecycle, and return the selected concrete model. Otherwise returns
     * a direct selection.
     *
     * <p>Routing runs once for the initial chat request; tool-call rounds reuse the selected
     * concrete model because it is saved in the tool-request context (see {@code
     * ChatModelAction#handleToolCalls}), so this method is only reached with a router name on the
     * initial request.
     */
    public static ResolvedModelRoute resolve(
            UUID requestId,
            String model,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            RunnerContext ctx)
            throws Exception {
        boolean isRouter;
        try {
            isRouter = ctx.hasResource(model, ResourceType.MODEL_ROUTER);
        } catch (Exception e) {
            throw failure(e);
        }
        if (!isRouter) {
            return ResolvedModelRoute.direct(model);
        }
        Map<String, Object> startMetadata = new LinkedHashMap<>();
        startMetadata.put(ModelRouterExecutionMetadataKeys.REQUEST_ID, requestId.toString());
        String executionId = null;
        try {
            ModelRouter router;
            RoutingStrategy strategy;
            RoutingExecutor executor;
            try {
                router = (ModelRouter) ctx.getResource(model, ResourceType.MODEL_ROUTER);
                startMetadata.put(
                        ModelRouterExecutionMetadataKeys.CANDIDATES,
                        new ArrayList<>(router.getCandidateNames()));
                startMetadata.put(
                        ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED,
                        router.isFallbackEnabled());
                executionId =
                        ExecutionReporters.started(
                                ctx,
                                ExecutionReporter.EntityTypes.MODEL_ROUTER,
                                model,
                                new LinkedHashMap<>(startMetadata));
                strategy = router.getStrategy();
                executor = RoutingExecutors.forType(strategy.getType());
                executor.prepare(strategy, ctx);
            } catch (Exception e) {
                throw failure(e);
            }
            RoutingContext routingContext =
                    new RoutingContext(
                            requestId,
                            model,
                            messages,
                            promptArgs,
                            router.getCandidates(),
                            router.getDefaultModel().orElse(null));

            RoutingDecision decision =
                    executor.usesDurableExecutionInternally()
                            ? persistPrecomputed(executor, strategy, routingContext, model, ctx)
                            : executeInsideBoundary(executor, strategy, routingContext, model, ctx);
            return normalizeAndFinish(
                    executionId,
                    requestId,
                    model,
                    router,
                    decision,
                    executor.decisionSource(),
                    ctx);
        } catch (Throwable error) {
            if (executionId == null) {
                String now = Instant.now().toString();
                executionId =
                        ExecutionReporters.startedAt(
                                ctx,
                                ExecutionReporter.EntityTypes.MODEL_ROUTER,
                                model,
                                new LinkedHashMap<>(startMetadata),
                                now);
                ExecutionReporters.failedAt(
                        ctx,
                        executionId,
                        ExecutionReporter.EntityTypes.MODEL_ROUTER,
                        model,
                        new LinkedHashMap<>(startMetadata),
                        error,
                        ExecutionReporter.ProblemCategories.MODEL_ROUTING_FAILED,
                        now);
            } else {
                ExecutionReporters.failed(
                        ctx,
                        executionId,
                        ExecutionReporter.EntityTypes.MODEL_ROUTER,
                        model,
                        new LinkedHashMap<>(startMetadata),
                        error,
                        ExecutionReporter.ProblemCategories.MODEL_ROUTING_FAILED);
            }
            throw error;
        }
    }

    /**
     * Executors without durable sub-calls run inside the persistence callable: on replay the stored
     * decision short-circuits the callable, so the executor is never re-invoked (a custom
     * executor's side effects do not re-execute).
     */
    private static RoutingDecision executeInsideBoundary(
            RoutingExecutor executor,
            RoutingStrategy strategy,
            RoutingContext routingContext,
            String model,
            RunnerContext ctx)
            throws Exception {
        return ctx.durableExecute(
                        routeDecisionCallable(
                                model, () -> executor.route(strategy, routingContext, ctx)))
                .unwrap();
    }

    /**
     * The single definition of the {@code route:<router>} persistence record — both execution
     * shapes persist through this callable, so the id scheme and result class cannot diverge.
     */
    private static DurableCallable<RoutingOutcome> routeDecisionCallable(
            String model, java.util.concurrent.Callable<RoutingDecision> body) {
        return new DurableCallable<>() {
            @Override
            public String getId() {
                // Deterministic across recovery re-processing: the durable store already
                // scopes call results by (key, sequence number, event, action), so the id
                // must NOT embed the request id — event ids are regenerated when Flink
                // rolls back and re-processes, and a non-deterministic id turns every
                // replay lookup into a miss (measured: 0/138 decisions replayed).
                return routeCallId(model);
            }

            @Override
            public Class<RoutingOutcome> getResultClass() {
                return RoutingOutcome.class;
            }

            @Override
            public RoutingOutcome call() throws Exception {
                RoutingOutcome outcome = new RoutingOutcome();
                try {
                    outcome.decision =
                            Objects.requireNonNull(
                                    body.call(), "Routing strategy returned a null decision");
                } catch (Exception e) {
                    outcome.error = failure(e).getMessage();
                }
                return outcome;
            }
        };
    }

    /**
     * Executors with their own flat durable calls (the judge's chat) run before the persistence
     * call so their records land as flat siblings ahead of the decision record. On recovery the
     * executor re-runs against its replayed sub-call records (deterministic and cheap — the judge
     * chat itself is never re-called), and the stored decision wins.
     */
    private static RoutingDecision persistPrecomputed(
            RoutingExecutor executor,
            RoutingStrategy strategy,
            RoutingContext routingContext,
            String model,
            RunnerContext ctx)
            throws Exception {
        RoutingDecision computed;
        try {
            computed = executor.route(strategy, routingContext, ctx);
        } catch (ChatModelInvoker.ChatAttemptFailed e) {
            throw failure(e.error);
        }
        return ctx.durableExecute(routeDecisionCallable(model, () -> computed)).unwrap();
    }

    /**
     * Shared post-durable handling for all executors, applied identically to fresh and replayed
     * decisions against the router's <i>current</i> candidates and default. A concrete selection
     * outside the candidate set is normalized to abstain, the same contract the judge applies to a
     * non-candidate verdict; abstain resolves to the current default, so a persisted decision
     * replays gracefully across candidate changes. The rejected name and the strategy's reason are
     * kept in the decision metadata for the {@code model_router} trace record. Normalization
     * happens after persistence, so the stored record keeps the strategy's original decision.
     */
    private static ResolvedModelRoute normalizeAndFinish(
            String executionId,
            UUID requestId,
            String model,
            ModelRouter router,
            RoutingDecision decision,
            String concreteSource,
            RunnerContext ctx) {
        if (!decision.isAbstain() && !router.isCandidate(decision.getSelectedModel())) {
            decision = rejectNonCandidate(decision);
        }
        String selectedModel;
        String decisionSource;
        if (decision.isAbstain()) {
            selectedModel = router.getDefaultModel().orElse(router.getCandidateNames().get(0));
            decisionSource = ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT;
        } else {
            selectedModel = decision.getSelectedModel();
            decisionSource = concreteSource;
        }
        return finish(
                executionId,
                requestId,
                model,
                router,
                decision,
                selectedModel,
                decisionSource,
                ctx);
    }

    /**
     * An abstaining copy of a non-candidate decision. The score is dropped because it rated the
     * rejected selection, not the default; the strategy's metadata is kept.
     */
    private static RoutingDecision rejectNonCandidate(RoutingDecision decision) {
        String rejected = decision.getSelectedModel();
        Map<String, Object> metadata = new HashMap<>(decision.getMetadata());
        metadata.put(REJECTED_MODEL_KEY, rejected);
        if (decision.getReason() != null) {
            metadata.put(REJECTED_REASON_KEY, decision.getReason());
        }
        return new RoutingDecision(
                null, true, "selected model '" + rejected + "' is not a candidate", null, metadata);
    }

    /** Shared tail: execution completion report + resolved route. */
    private static ResolvedModelRoute finish(
            String executionId,
            UUID requestId,
            String model,
            ModelRouter router,
            RoutingDecision decision,
            String selectedModel,
            String decisionSource,
            RunnerContext ctx) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ModelRouterExecutionMetadataKeys.REQUEST_ID, requestId.toString());
        metadata.put(
                ModelRouterExecutionMetadataKeys.CANDIDATES,
                new ArrayList<>(router.getCandidateNames()));
        metadata.put(ModelRouterExecutionMetadataKeys.SELECTED_MODEL, selectedModel);
        metadata.put(ModelRouterExecutionMetadataKeys.DECISION_SOURCE, decisionSource);
        metadata.put(ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED, router.isFallbackEnabled());
        if (decision.getReason() != null) {
            metadata.put(ModelRouterExecutionMetadataKeys.REASON, decision.getReason());
        }
        if (decision.getScore() != null) {
            metadata.put(ModelRouterExecutionMetadataKeys.SCORE, decision.getScore());
        }
        if (!decision.getMetadata().isEmpty()) {
            metadata.put(
                    ModelRouterExecutionMetadataKeys.METADATA,
                    new LinkedHashMap<>(decision.getMetadata()));
        }
        ExecutionReporters.succeeded(
                ctx, executionId, ExecutionReporter.EntityTypes.MODEL_ROUTER, model, metadata);
        return new ResolvedModelRoute(
                model,
                selectedModel,
                router.getCandidateNames(),
                true,
                router.isFallbackEnabled(),
                decisionSource,
                decision.getReason(),
                decision.getScore(),
                decision.getMetadata(),
                router.getEscalation().orElse(null),
                0);
    }
}
