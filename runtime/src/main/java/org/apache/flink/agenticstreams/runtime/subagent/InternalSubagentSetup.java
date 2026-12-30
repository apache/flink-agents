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

package org.apache.flink.agenticstreams.runtime.subagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.subagent.InternalSubagentResourceDescriptorBuilder;
import org.apache.flink.agenticstreams.api.subagent.SubagentFuture;
import org.apache.flink.agenticstreams.api.subagent.SubagentResult;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.plan.subagent.InternalSubagentPlans;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.condition.ActionMatcher;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphExecution;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphFuture;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.util.ExceptionUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runtime setup for an internal sub-agent: a child {@link AgentPlan} compiled from an {@code Agent}
 * registered as an {@code AGENT} resource. The plan module serializes the child plan and scope
 * (through an ordinary resource descriptor); this runtime class owns everything the invocation
 * needs at execution time.
 *
 * <p>Calls share {@link SubgraphExecution} with built-in chat calls.
 *
 * <p>This adapter retains only what outlives one call: the pooled child resource caches. The calls
 * themselves live in the operator-wide invocation registry under their {@code sessionId#callId} id,
 * and record cleanup goes through {@code SubgraphCallManager}.
 */
public class InternalSubagentSetup extends SubagentSetup {

    /**
     * Serializes the child plan with the same configuration {@code RunnerContextImpl} uses for the
     * root plan so child caches initialize an equivalent Python {@code AgentPlan} once at startup.
     */
    private static final ObjectMapper PLAN_MAPPER = JacksonMapperFactory.builder().build();

    private static final AtomicLong NEXT_SCOPE_ID = new AtomicLong();

    private final String scope;

    private final AgentPlan plan;

    private final Map<String, ResourceCache> childCaches = new HashMap<>();

    /** This scope's graph contract, one instance per setup since it holds no per-call state. */
    private final InternalSubagentDefinition definition;

    /** Lazily built event-to-action matcher for the plan. */
    private ActionMatcher actionMatcher;

    /** Lazily serialized plan JSON. See {@link #getPlanJson()}. */
    private String planJson;

    public InternalSubagentSetup(ResourceDescriptor descriptor, ResourceContext context) {
        super(descriptor, context);
        this.scope = descriptor.getArgument(InternalSubagentResourceDescriptorBuilder.SCOPE);
        if (scope == null || scope.isBlank()) {
            throw new IllegalArgumentException("Internal sub-agent requires a scope");
        }
        this.plan = InternalSubagentPlans.decode(descriptor);
        this.definition = new InternalSubagentDefinition(this);
    }

    InternalSubagentDefinition definition() {
        return definition;
    }

    public String getScope() {
        return scope;
    }

    public AgentPlan getPlan() {
        return plan;
    }

    /**
     * The child plan JSON, serialized once and cached. Sent once when initializing the child
     * resource scope so the Python runtime builds and caches the child plan under this scope's
     * unique key; later lookups resolve that scope by name via {@code
     * RunnerContextImpl.getActiveScopeName()}.
     */
    public String getPlanJson() {
        if (planJson == null) {
            try {
                planJson = PLAN_MAPPER.writeValueAsString(plan);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(
                        "Failed to serialize the child plan for scope " + scope, e);
            }
        }
        return planJson;
    }

    /**
     * Matches the child plan's actions against a forwarded event, applying the same event-type and
     * condition-expression filtering the root router uses. Built lazily because the index depends
     * only on the immutable child plan.
     */
    public List<Action> matchActions(Event event) {
        if (actionMatcher == null) {
            actionMatcher = new ActionMatcher(plan);
        }
        return actionMatcher.match(event);
    }

    /**
     * Returns the handle running the common graph-call chain when it resolves. Nothing is issued
     * here, so a handle that is never resolved issues no call.
     */
    SubagentFuture execute(
            RunnerContext ctx,
            Object prompt,
            String sessionId,
            String callId,
            PendingSubagentCallRegistry registry) {
        return new SubagentFutureImpl(
                sessionId,
                callId,
                ctx,
                () -> {
                    try {
                        SubgraphExecution.requireReleasableOperator((RunnerContextImpl) ctx);
                    } catch (RuntimeException failure) {
                        throw UncapturableException.wrap(failure);
                    }
                    return new SubgraphFuture<>(
                            (RunnerContextImpl) ctx,
                            () -> invocation((RunnerContextImpl) ctx, sessionId, callId),
                            prompt,
                            result -> result);
                },
                registry,
                () -> false,
                () -> {});
    }

    /** The call one action issues against this scope's child plan under the assigned identity. */
    public SubgraphInvocation<SubagentResult> invocation(
            RunnerContextImpl ctx, String sessionId, String callId) {
        return definition.newInvocation(
                ctx, InternalSubagentDefinition.identity(sessionId, callId), ctx.getRecordKey());
    }

    /** The environment this scope's child actions run in: the child plan and its cache. */
    public RunnerContextImpl.ResourceScope childScope(RunnerContextImpl runner) {
        ResourceCache childCache =
                getOrCreateChildCache(
                        Thread.currentThread().getContextClassLoader(),
                        runner.currentResourceCache());
        return new RunnerContextImpl.ResourceScope(plan, childCache);
    }

    /**
     * The pooled child resource cache for this scope, inheriting resource resolution and the Python
     * bridge from the root cache. It receives a unique scope key so identical child plans or nested
     * sub-agents reusing the same local scope name initialize separate Python resource caches and
     * bind to their own child Java resource contexts.
     */
    public ResourceCache getOrCreateChildCache(
            ClassLoader userCodeClassLoader, ResourceCache rootResourceCache) {
        String planJson = getPlanJson();
        return childCaches.computeIfAbsent(
                scope,
                k -> {
                    String scopeKey = scope + "#" + NEXT_SCOPE_ID.incrementAndGet();
                    ResourceCache cache =
                            new ResourceCache(
                                    plan.getResourceProviders(),
                                    plan.getHookBindings(),
                                    userCodeClassLoader,
                                    rootResourceCache,
                                    scopeKey);
                    try {
                        cache.initializeResourceScope(planJson);
                        cache.validateToolHookBindings();
                        return cache;
                    } catch (Exception failure) {
                        try {
                            cache.close();
                        } catch (Exception closeFailure) {
                            failure.addSuppressed(closeFailure);
                        }
                        throw new IllegalStateException(
                                "Failed to initialize resource scope for sub-agent '" + scope + "'",
                                failure);
                    }
                });
    }

    @Override
    public void close() throws Exception {
        Throwable failure = null;
        for (ResourceCache cache : childCaches.values()) {
            try {
                cache.close();
            } catch (Throwable closeFailure) {
                failure = ExceptionUtils.firstOrSuppressed(closeFailure, failure);
            }
        }
        childCaches.clear();
        if (failure != null) {
            ExceptionUtils.rethrowException(failure);
        }
    }
}
