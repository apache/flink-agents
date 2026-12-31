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

package org.apache.flink.agenticstreams.runtime.operator;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agenticstreams.runtime.memory.MemoryScope;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.subgraph.RoutingOnlyDefinition;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphDefinition;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A runtime-only adapter for an arbitrary fan-out graph, without ChatAction or a subagent setup.
 */
@EnabledForJreRange(min = JRE.JAVA_21)
@Timeout(30)
public class SubgraphCallTest {
    public static void caller(Event event, RunnerContext ctx) throws Exception {
        RunnerContextImpl runner = (RunnerContextImpl) ctx;
        Map<String, Action> actions = runner.currentPlan().getActions();
        SubgraphDefinition<Integer> definition =
                new RoutingOnlyDefinition<>() {
                    @Override
                    public List<Action> matchActions(Event input) {
                        if ("start".equals(input.getType())) {
                            return List.of(actions.get("first"), actions.get("second"));
                        }
                        if ("next".equals(input.getType())) {
                            return List.of(actions.get("third"));
                        }
                        return List.of();
                    }

                    @Override
                    public boolean isOutput(Event output) {
                        return "result".equals(output.getType());
                    }

                    @Override
                    public Integer finish(List<Event> outputs) {
                        return outputs.size();
                    }
                };
        ctx.getShortTermMemory().set("shared", "caller");
        // Sharing the caller's store instances, rather than merely the same keyed state, is a
        // policy this graph opts into; a call without one gets stores built over the root state.
        RunnerContextImpl.MemoryContext callerMemory = runner.getMemoryContext();
        SubgraphInvocation<Integer> call =
                new SubgraphInvocation<>(
                        "custom",
                        "key",
                        definition,
                        new MemoryScope(
                                callerMemory.getSensoryMemStore(),
                                callerMemory.getShortTermMemStore()),
                        runner.getResourceScope());
        runner.getSubgraphCalls().register(call);
        ctx.sendEvent(new SubgraphEvent(call.getId(), new Event("start"), true));
        int results =
                ctx.durableExecuteAsync(
                                new DurableCallable<Integer>() {
                                    @Override
                                    public String getId() {
                                        return "custom-result";
                                    }

                                    @Override
                                    public Class<Integer> getResultClass() {
                                        return Integer.class;
                                    }

                                    @Override
                                    public Integer call() throws Exception {
                                        return call.awaitResult();
                                    }
                                })
                        .await();
        ctx.sendEvent(new OutputEvent(results));
    }

    public static void first(Event event, RunnerContext ctx) throws Exception {
        assertThat(event.getType()).isEqualTo("start");
        assertThat(ctx.getShortTermMemory().get("shared").getValue()).isEqualTo("caller");
        ctx.sendEvent(new Event("result"));
    }

    public static void second(Event event, RunnerContext ctx) {
        ctx.sendEvent(new Event("next"));
    }

    public static void third(Event event, RunnerContext ctx) {
        ctx.sendEvent(new Event("result"));
    }

    public static void leaked(Event event, RunnerContext ctx) {
        throw new AssertionError("Internal graph output reached outer listeners");
    }

    @Test
    void routesArbitraryGraphPrivatelyAndWaitsForAllBranches() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness =
                newHarness(true)) {
            harness.open();
            harness.processElement(new StreamRecord<>("key"));
            ((ActionExecutionOperator<?, ?>) harness.getOperator()).waitInFlightEventsFinished();
            assertThat(harness.getRecordOutput()).hasSize(1);
            assertThat(harness.getRecordOutput().iterator().next().getValue()).isEqualTo(2);
        }
    }

    @Test
    void subgraphActionsTrackPendingAndSchedulingMetricsOnSerialEngine() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness =
                newHarness(false)) {
            harness.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) harness.getOperator();
            FlinkAgentsMetricGroupImpl metricGroup = metricGroup(operator);
            AtomicLong secondPendingWhileFirstStarts = new AtomicLong(-1L);
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        @Override
                        public void onActionStarted(ActionTask task) {
                            if ("first".equals(task.getAction().getName())) {
                                FlinkAgentsMetricGroupImpl secondMetrics =
                                        metricGroup.getSubGroup("action", "second");
                                secondPendingWhileFirstStarts.set(
                                        gauge(secondMetrics, "numOfPendingActionTasks"));
                            }
                        }
                    });

            harness.processElement(new StreamRecord<>("key"));
            operator.waitInFlightEventsFinished();

            assertThat(harness.getRecordOutput()).hasSize(1);
            assertThat(harness.getRecordOutput().iterator().next().getValue()).isEqualTo(2);
            assertThat(secondPendingWhileFirstStarts.get())
                    .as("sibling subgraph child must be counted as pending before it is dequeued")
                    .isEqualTo(1L);

            for (String name : List.of("caller", "first", "second", "third")) {
                FlinkAgentsMetricGroupImpl actionMetrics = metricGroup.getSubGroup("action", name);
                assertThat(gauge(actionMetrics, "numOfPendingActionTasks"))
                        .as("pending gauge for %s must return to 0 after completion", name)
                        .isZero();
                assertThat(actionMetrics.getHistogram("actionSchedulingLatencyMs").getCount())
                        .as("scheduling latency must be recorded for %s", name)
                        .isEqualTo(1L);
            }
        }
    }

    private static KeyedOneInputStreamOperatorTestHarness<String, String, Object> newHarness(
            boolean includeLeakGuard) throws Exception {
        Agent agent = new Agent();
        agent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                SubgraphCallTest.class.getMethod("caller", Event.class, RunnerContext.class));
        for (String name : List.of("first", "second", "third")) {
            agent.addAction(
                    new String[] {"unused"},
                    SubgraphCallTest.class.getMethod(name, Event.class, RunnerContext.class));
        }
        if (includeLeakGuard) {
            agent.addAction(
                    new String[] {"start", "next", "result"},
                    SubgraphCallTest.class.getMethod("leaked", Event.class, RunnerContext.class));
        }
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new ActionExecutionOperatorFactory<>(new AgentPlan(agent), true),
                (KeySelector<String, String>) value -> value,
                TypeInformation.of(String.class));
    }

    private static FlinkAgentsMetricGroupImpl metricGroup(ActionExecutionOperator<?, ?> operator)
            throws Exception {
        Field field = ActionExecutionOperator.class.getDeclaredField("metricGroup");
        field.setAccessible(true);
        return (FlinkAgentsMetricGroupImpl) field.get(operator);
    }

    private static long gauge(FlinkAgentsMetricGroupImpl metricGroup, String name) {
        return ((Number) metricGroup.getGauge(name).getValue()).longValue();
    }
}
