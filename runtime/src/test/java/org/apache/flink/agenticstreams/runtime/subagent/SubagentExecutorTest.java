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

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.BaseDeferredSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.SubagentCall;
import org.apache.flink.agenticstreams.api.subagent.SubagentFuture;
import org.apache.flink.agenticstreams.api.subagent.SubagentResult;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.operator.ActionExecutionOperator;
import org.apache.flink.agenticstreams.runtime.operator.ActionExecutionOperatorFactory;
import org.apache.flink.agenticstreams.runtime.operator.ActionTask;
import org.apache.flink.agenticstreams.runtime.operator.JavaActionTask;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.api.java.typeutils.TypeExtractor;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Framework-owned identity allocation, lifecycle transfer and per-resource execution state. */
public class SubagentExecutorTest {

    private static final String RESOURCE_NAME = "allocating";

    @BeforeEach
    public void resetCaptures() {
        AllocatingCaptureSetup.reset();
    }

    /** Captures every assigned {@code (sessionId, callId)} pair like a collecting setup. */
    public static class AllocatingCaptureSetup extends BaseDeferredSubagentSetup {

        public AllocatingCaptureSetup() {
            this(
                    ResourceDescriptor.Builder.newBuilder(AllocatingCaptureSetup.class.getName())
                            .build(),
                    null);
        }

        public AllocatingCaptureSetup(
                ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        private static final List<String[]> CAPTURES =
                Collections.synchronizedList(new ArrayList<>());

        /** Clears all captures. Call before each independent scenario. */
        public static void reset() {
            CAPTURES.clear();
        }

        /** Snapshot of every assignment since the last {@link #reset()}, in creation order. */
        public static List<String[]> captures() {
            synchronized (CAPTURES) {
                return new ArrayList<>(CAPTURES);
            }
        }

        @Override
        public SubagentCall prepare(
                RunnerContext ctx, Object prompt, String sessionId, String callId) {
            CAPTURES.add(new String[] {sessionId, callId, String.valueOf(prompt)});
            return () -> SubagentResult.ok(sessionId + "|" + callId + "|" + prompt);
        }
    }

    @SuppressWarnings("unused")
    public static void shortForms(Event event, RunnerContext ctx) throws Exception {
        BaseDeferredSubagentSetup setup =
                (BaseDeferredSubagentSetup) ctx.getResource(RESOURCE_NAME, ResourceType.AGENT);
        SubagentFuture noIds = setup.submit(ctx, "a");
        SubagentFuture sessionOnly = setup.submit(ctx, "b", "given-session");
        ctx.sendEvent(
                new OutputEvent(noIds.await().getResult() + "|" + sessionOnly.await().getResult()));
    }

    @SuppressWarnings("unused")
    public static void twoStreams(Event event, RunnerContext ctx) throws Exception {
        BaseDeferredSubagentSetup first =
                (BaseDeferredSubagentSetup) ctx.getResource("stream-a", ResourceType.AGENT);
        BaseDeferredSubagentSetup second =
                (BaseDeferredSubagentSetup) ctx.getResource("stream-b", ResourceType.AGENT);
        first.submit(ctx, "a").await();
        second.submit(ctx, "b").await();
        ctx.sendEvent(new OutputEvent("done"));
    }

    @Test
    void shortFormsAssignIdsFromTheExecutingTask() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness = harness(plan())) {
            harness.open();
            run(harness, 1L);
            run(harness, 2L);

            List<String[]> captures = AllocatingCaptureSetup.captures();
            assertThat(captures).hasSize(4);

            // The no-id form assigns a fresh session and the first call within it.
            String[] first = captures.get(0);
            assertThat(first[2]).isEqualTo("a");
            assertThat(first[0]).endsWith("-0");
            assertThat(first[1]).isNotBlank();

            // The session-only form assigns the call id under the given session.
            String[] second = captures.get(1);
            assertThat(second[0]).isEqualTo("given-session");
            assertThat(second[1]).isNotBlank().isNotEqualTo(captures.get(3)[1]);

            // Another key runs under another namespace, so the assigned session differs.
            String[] third = captures.get(2);
            assertThat(third[0]).endsWith("-0");
            assertThat(third[0]).isNotEqualTo(first[0]);

            assertThat(harness.getRecordOutput()).hasSize(2);
        }
    }

    @Test
    void setupsSharingOneActionAllocateDisjointIds() throws Exception {
        Agent agent = new Agent();
        agent.addResource(
                "stream-a", ResourceType.AGENT, new AllocatingCaptureSetup().getDescriptor());
        agent.addResource(
                "stream-b", ResourceType.AGENT, new AllocatingCaptureSetup().getDescriptor());
        agent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                SubagentExecutorTest.class.getMethod(
                        "twoStreams", Event.class, RunnerContext.class));
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness =
                harness(new AgentPlan(agent, new AgentConfiguration()))) {
            harness.open();
            run(harness, 1L);

            // Both sub-agents count in the same action execution but carry distinct injected
            // subagent names, so their first sessions must not collide.
            List<String[]> captures = AllocatingCaptureSetup.captures();
            assertThat(captures).hasSize(2);
            assertThat(captures.get(0)[0]).isNotEqualTo(captures.get(1)[0]);
        }
    }

    @Test
    void transferMovesThePendingCallRegistryOntoADifferentContinuation() throws Exception {
        SubagentExecutor executor =
                SubagentExecutor.create(new MockDeferredSubagentSetup(), RESOURCE_NAME);
        ActionTask from = task("act", 1L);
        ActionTask to = task("act-next", 2L);
        executor.onActionPrepared(from);
        executor.currentTaskRegistry().trackPendingSubagentCall("sid#call-1");
        executor.onActionTransferred(from, to);
        executor.onActionPrepared(to);
        assertThatThrownBy(() -> executor.onActionFinishing(to))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("act-next")
                .hasMessageContaining("sid#call-1");
    }

    public static void echo(Event event, RunnerContext ctx) {
        ctx.sendEvent(new OutputEvent("done"));
    }

    public static void dropAfterResume(Event event, RunnerContext ctx) throws Exception {
        SubagentSetup child = (SubagentSetup) ctx.getResource("child", ResourceType.AGENT);
        child.submit(ctx, "first").await();
        child.submit(ctx, "second", "session", "dropped");
    }

    @Test
    @Timeout(30)
    void resumedCallerTracksNewHandlesAfterTheChildUsedTheRunner() throws Exception {
        Agent child = new Agent();
        child.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                SubagentExecutorTest.class.getMethod("echo", Event.class, RunnerContext.class));
        Agent caller = new Agent();
        caller.addResource("child", ResourceType.AGENT, child);
        caller.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                SubagentExecutorTest.class.getMethod(
                        "dropAfterResume", Event.class, RunnerContext.class));
        AgentPlan plan = new AgentPlan(caller);
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, true);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness = harness(plan)) {
            harness.open();
            assertThatThrownBy(() -> run(harness, 1L))
                    .rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("dropAfterResume")
                    .hasMessageContaining("session#dropped");
        }
    }

    private static ActionTask task(String actionName, long sequenceNumber) throws Exception {
        Action action =
                new Action(
                        actionName,
                        new JavaFunction(
                                SubagentExecutorTest.class.getName(),
                                "shortForms",
                                new Class[] {Event.class, RunnerContext.class}),
                        Collections.singletonList(InputEvent.EVENT_TYPE));
        return new JavaActionTask(
                "k",
                new Event(UUID.randomUUID(), "TestEvent", Collections.emptyMap()),
                action,
                sequenceNumber);
    }

    @Test
    void materializationKeepsNamesInRuntimeExecutors() throws Exception {
        Agent rootAgent = new Agent();
        rootAgent.addResource(
                "root-setup", ResourceType.AGENT, new AllocatingCaptureSetup().getDescriptor());
        ResourceCache rootCache =
                new ResourceCache(new AgentPlan(rootAgent).getResourceProviders());
        BaseDeferredSubagentSetup rootSetup =
                (BaseDeferredSubagentSetup) rootCache.getResource("root-setup", ResourceType.AGENT);
        assertThat(rootCache.getSubagentExecutor(rootSetup).getSubagentName())
                .isEqualTo("root-setup");

        // A child cache injects the local resource name as resolved in the child plan: the
        // enclosing scope is routing-level context the setup never sees.
        Agent childAgent = new Agent();
        childAgent.addResource(
                "nested", ResourceType.AGENT, new AllocatingCaptureSetup().getDescriptor());
        ResourceCache childCache =
                new ResourceCache(
                        new AgentPlan(childAgent).getResourceProviders(),
                        Thread.currentThread().getContextClassLoader(),
                        rootCache);
        BaseDeferredSubagentSetup nestedSetup =
                (BaseDeferredSubagentSetup) childCache.getResource("nested", ResourceType.AGENT);
        assertThat(childCache.getSubagentExecutor(nestedSetup).getSubagentName())
                .isEqualTo("nested");
    }

    @SuppressWarnings("unchecked")
    private static void run(
            KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness, long value)
            throws Exception {
        harness.processElement(new StreamRecord<>(value));
        ((ActionExecutionOperator<Long, Object>) harness.getOperator())
                .waitInFlightEventsFinished();
    }

    private static AgentPlan plan() throws Exception {
        Agent agent = new Agent();
        agent.addResource(
                RESOURCE_NAME, ResourceType.AGENT, new AllocatingCaptureSetup().getDescriptor());
        agent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                SubagentExecutorTest.class.getMethod(
                        "shortForms", Event.class, RunnerContext.class));
        return new AgentPlan(agent, new AgentConfiguration());
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness(
            AgentPlan plan) throws Exception {
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new ActionExecutionOperatorFactory<>(plan, true),
                (KeySelector<Long, Long>) value -> value,
                TypeExtractor.getForClass(Long.class));
    }
}
