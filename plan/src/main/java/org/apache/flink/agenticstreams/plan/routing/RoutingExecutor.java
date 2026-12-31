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

import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingContext;
import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingDecision;
import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingStrategy;
import org.apache.flink.agenticstreams.api.context.RunnerContext;

/**
 * The plan-side execution contract for a declared {@link RoutingStrategy}: one implementation per
 * {@link org.apache.flink.agenticstreams.api.chat.model.routing.RoutingStrategyType}, resolved by
 * {@link RoutingExecutors}. {@link ModelRoutingResolver} owns everything the executors share — the
 * single durable {@code "route:<router>"} persistence boundary, decision normalization, and {@code
 * model_router} execution reporting — so an executor only turns a declaration plus request context
 * into a {@link RoutingDecision}.
 *
 * <p>Durable sequencing contract: the engine's durable substrate replays a <b>flat, order-matched
 * call sequence</b> per action — durable calls cannot nest (a nested call would persist before its
 * enclosing call, but replay consults the enclosing call first, clearing the recovery state). An
 * executor that needs durable sub-calls of its own (the judge's chat call) therefore declares
 * {@link #usesDurableExecutionInternally()} and is invoked <i>before</i> the resolver's persistence
 * call, so its records land as flat siblings ahead of the decision record; on replay the executor
 * re-runs cheaply against its replayed sub-call records, and the replayed decision wins. Executors
 * without durable sub-calls run <i>inside</i> the persistence boundary and are never re-invoked on
 * replay.
 */
interface RoutingExecutor {

    /**
     * Whether {@code route()} invokes durable execution internally (its own flat durable calls via
     * the {@link RunnerContext}) and therefore must run outside the resolver's outer {@code
     * route:<router>} durable boundary (see the class contract). Pure executors keep the default.
     */
    default boolean usesDurableExecutionInternally() {
        return false;
    }

    /**
     * The {@link org.apache.flink.agenticstreams.api.trace.ModelRouterExecutionMetadataKeys}
     * decision source recorded for a concrete (non-abstain) decision from this executor.
     */
    String decisionSource();

    /**
     * Idempotent per-request preparation, invoked by the resolver <i>outside</i> the persistence
     * boundary — a failure here is thrown fresh on every request (handled by the request's normal
     * error policy) instead of being persisted as the routing decision's durable record and
     * replayed forever. Used for lazily materializing per-declaration state whose construction can
     * fail transiently (the custom executor's user constructor). Must not issue durable calls.
     */
    default void prepare(RoutingStrategy strategy, RunnerContext ctx) throws Exception {}

    /**
     * Executes the declared strategy for one request. An abstain decision resolves to the router's
     * default model; an ordinary strategy failure produces a failed chat response. Runtime and
     * cancellation failures propagate to the runner.
     */
    RoutingDecision route(RoutingStrategy strategy, RoutingContext context, RunnerContext ctx)
            throws Exception;
}
