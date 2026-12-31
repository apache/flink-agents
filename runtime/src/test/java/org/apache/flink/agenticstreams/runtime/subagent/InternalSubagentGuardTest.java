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
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.InternalSubagentResourceDescriptorBuilder;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.runtime.operator.ActionExecutionOperator;
import org.apache.flink.agenticstreams.runtime.operator.ActionExecutionOperatorFactory;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A serial runtime without continuations must reject internal calls before dispatching a child
 * graph, since waiting for the child would otherwise block the mailbox.
 */
public class InternalSubagentGuardTest {
    private static final AtomicInteger CHILD_CALLS = new AtomicInteger();

    @Test
    @Timeout(30)
    @EnabledForJreRange(max = JRE.JAVA_20)
    void serialRuntimeWithoutContinuationsRejectsInternalCall() throws Exception {
        CHILD_CALLS.set(0);
        Agent child = new Agent();
        child.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                InternalSubagentGuardTest.class.getMethod(
                        "child", Event.class, RunnerContext.class));
        Agent parent = new Agent();
        parent.addResource(
                "child",
                ResourceType.AGENT,
                new InternalSubagentResourceDescriptorBuilder().agent(child).build());
        parent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                InternalSubagentGuardTest.class.getMethod(
                        "caller", Event.class, RunnerContext.class));
        AgentPlan plan = new AgentPlan(parent);
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        try (var harness =
                new KeyedOneInputStreamOperatorTestHarness<Long, Long, Object>(
                        new ActionExecutionOperatorFactory<>(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            harness.open();
            Throwable failure =
                    catchThrowable(
                            () -> {
                                harness.processElement(new StreamRecord<>(1L));
                                ((ActionExecutionOperator<?, ?>) harness.getOperator())
                                        .waitInFlightEventsFinished();
                            });
            assertThat(UncapturableException.isUncapturable(failure)).isTrue();
            assertThat(failure)
                    .hasRootCauseInstanceOf(UnsupportedOperationException.class)
                    .hasStackTraceContaining("stackful suspension");
            assertThat(CHILD_CALLS).hasValue(0);
            assertThat(harness.getRecordOutput()).isEmpty();
        }
    }

    public static void caller(Event event, RunnerContext ctx) throws Exception {
        SubagentSetup child = (SubagentSetup) ctx.getResource("child", ResourceType.AGENT);
        child.submit(ctx, "prompt").await();
        ctx.sendEvent(new OutputEvent("done"));
    }

    public static void child(Event event, RunnerContext ctx) {
        CHILD_CALLS.incrementAndGet();
        ctx.sendEvent(new OutputEvent("child-result"));
    }
}
