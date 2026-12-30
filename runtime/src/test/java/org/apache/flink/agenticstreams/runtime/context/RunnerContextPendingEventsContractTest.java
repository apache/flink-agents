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
package org.apache.flink.agenticstreams.runtime.context;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphDefinition;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.agenticstreams.runtime.utils.RuntimeIdentity;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests the per-task pending-event isolation contract. */
class RunnerContextPendingEventsContractTest {

    @Test
    void rootActionDrainsOnlyCallBootstrapsBeforeCompletion() {
        RunnerContextImpl context = newContext();
        RunnerContextImpl.MemoryContext memory = new RunnerContextImpl.MemoryContext(null, null);
        List<Event> buffer = new ArrayList<>();
        Event first = new Event("first");
        Event second = new Event("second");
        SubgraphEvent bootstrap = new SubgraphEvent("child-call", new InputEvent(1L), true);

        context.switchActionContext("action", memory, buffer, null, "key", "obs", false, null);
        context.sendEvent(first);
        context.sendEvent(bootstrap);
        context.sendEvent(second);

        assertThat(context.drainEventsAtActionYield(42L)).containsExactly(bootstrap);
        assertThat(bootstrap.getSourceTimestamp()).isEqualTo(42L);
        assertThat(context.drainEventsAtActionYield(42L)).isEmpty();
        assertThat(context.getPendingEvents()).isSameAs(buffer).containsExactly(first, second);
        assertThat(first.getSourceTimestamp()).isNull();
        assertThat(second.getSourceTimestamp()).isNull();

        assertThat(context.drainEventsAtActionFinish(100L)).containsExactly(first, second);
        assertThat(first.getSourceTimestamp()).isEqualTo(100L);
        assertThat(second.getSourceTimestamp()).isEqualTo(100L);
        context.checkNoPendingEvents();
    }

    @Test
    void childActionRetainsSameCallEventsUntilCompletion() {
        RunnerContextImpl context = newContext();
        context.setSubgraphInvocation(
                new SubgraphInvocation<>(
                        "child-call",
                        "key",
                        org.mockito.Mockito.mock(SubgraphDefinition.class),
                        null));
        Event next = new Event("next");
        SubgraphEvent nestedCall = new SubgraphEvent("nested-call", new InputEvent(1L), true);
        SubgraphEvent nestedSession =
                new SubgraphEvent("nested-session-call", new InputEvent(2L), true);
        context.sendEvent(next);
        context.sendEvent(nestedCall);
        context.sendEvent(nestedSession);
        Event forwarded = context.getPendingEvents().get(0);

        assertThat(context.drainEventsAtActionYield(null))
                .containsExactly(nestedCall, nestedSession);
        assertThat(context.drainEventsAtActionYield(null)).isEmpty();
        assertThat(context.getPendingEvents()).containsExactly(forwarded);
        assertThat(((SubgraphEvent) forwarded).getDelegate().getType()).isEqualTo(next.getType());
        assertThat(context.drainEventsAtActionFinish(null)).containsExactly(forwarded);
        context.checkNoPendingEvents();
    }

    @Test
    void bufferedEventsStayIsolatedPerTaskAcrossContextSwitches() {
        RunnerContextImpl context = newContext();
        RunnerContextImpl.MemoryContext memoryA = new RunnerContextImpl.MemoryContext(null, null);
        RunnerContextImpl.MemoryContext memoryB = new RunnerContextImpl.MemoryContext(null, null);
        List<Event> bufferA = new ArrayList<>();
        List<Event> bufferB = new ArrayList<>();
        Event eventA = new Event("event-a");

        context.switchActionContext(
                "action-a", memoryA, bufferA, null, "key-a", "obs-a", false, null);
        context.sendEvent(eventA);
        assertThat(context.drainEventsAtActionYield(null)).isEmpty();

        context.switchActionContext(
                "action-b", memoryB, bufferB, null, "key-b", "obs-b", false, null);
        assertThat(context.drainEventsAtActionFinish(null)).isEmpty();
        context.checkNoPendingEvents();

        context.switchActionContext(
                "action-a", memoryA, bufferA, null, "key-a", "obs-a", false, null);
        assertThat(context.drainEventsAtActionFinish(null)).containsExactly(eventA);
        context.checkNoPendingEvents();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inputEventCannotBeSent(boolean insideSubgraph) {
        RunnerContextImpl context = newContext();
        List<Event> buffer = new ArrayList<>();
        context.switchActionContext(
                "answer",
                new RunnerContextImpl.MemoryContext(null, null),
                buffer,
                null,
                "key",
                "obs",
                false,
                null);
        if (insideSubgraph) {
            context.setSubgraphInvocation(
                    new SubgraphInvocation<>(
                            "child-call",
                            "key",
                            org.mockito.Mockito.mock(SubgraphDefinition.class),
                            null));
        }

        // A generic Event with the InputEvent type is rejected as well.
        for (Event event :
                List.of(
                        new InputEvent(1L),
                        new Event(InputEvent.EVENT_TYPE, Map.of("input", 1L)))) {
            assertThatThrownBy(() -> context.sendEvent(event))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(
                            "Action 'answer' cannot send an InputEvent. The framework creates an "
                                    + "InputEvent for each input record. To trigger another Action "
                                    + "in the current run, send a custom Event instead, for "
                                    + "example new Event(\"retry\").");
        }
        assertThat(buffer).isEmpty();
    }

    private static RunnerContextImpl newContext() {
        RunnerContextImpl context =
                new RunnerContextImpl(
                        new FlinkAgentsMetricGroupImpl(
                                UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup()),
                        () -> {},
                        new AgentPlan(new HashMap<>(), new HashMap<>()),
                        null,
                        "job",
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        context.setOutputIdentities(new RuntimeIdentity.OutputIdentityAllocator("test-execution"));
        return context;
    }
}
