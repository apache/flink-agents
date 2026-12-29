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

package org.apache.flink.agenticstreams.api.trace;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for Event flow and execution relationships in {@link TraceContext}. */
class TraceContextTest {

    @Test
    void eventAndActionContextsDescribeTheirOwnEntitiesWithinOneRun() {
        TraceContext run =
                TraceContext.forAgentRun("run-1", "order-1", "order-agent", "attempt-1", Map.of());
        TraceContext input = TraceContext.forEvent(run, "InputEvent", "event-1", null, null);
        TraceContext action = TraceContext.forAction(run, "create_order", "event-1");
        TraceContext output =
                TraceContext.forEvent(action, "OrderCreated", "event-2", "event-1", "create_order");
        TraceContext nextAction =
                TraceContext.forAction(output, run.getExecutionId(), "ship_order", "event-2");
        TraceContext replayedAction = action.restartAction(true, "attempt-2");

        assertThat(input.getInputRunId()).isEqualTo(run.getInputRunId());
        assertThat(input.getEntityMetadata()).containsOnlyKeys("eventId");
        assertThat(input.getExecutionId()).isNull();
        assertThat(action.getParentExecutionId()).isEqualTo("attempt-1");
        assertThat(action.getEntityMetadata()).containsEntry("triggerEventId", "event-1");
        assertThat(output.getEntityType()).isEqualTo("event");
        assertThat(output.getEntityName()).isEqualTo("OrderCreated");
        assertThat(output.getExecutionId()).isNull();
        assertThat(output.getParentExecutionId()).isNull();
        assertThat(output.getBusinessKey()).isEqualTo("order-1");
        assertThat(output.getAgentName()).isEqualTo("order-agent");
        assertThat(output.getEntityMetadata())
                .containsEntry("eventId", "event-2")
                .containsEntry("producerExecutionId", action.getExecutionId())
                .containsEntry("upstreamEventId", "event-1")
                .containsEntry("upstreamActionName", "create_order")
                .doesNotContainKey("triggerEventId");
        assertThat(nextAction.getInputRunId()).isEqualTo(run.getInputRunId());
        assertThat(nextAction.getExecutionId()).isNotEqualTo(action.getExecutionId());
        assertThat(nextAction.getParentExecutionId()).isEqualTo("attempt-1");
        assertThat(nextAction.getEntityMetadata()).containsEntry("triggerEventId", "event-2");
        assertThat(replayedAction.getParentExecutionId()).isEqualTo("attempt-2");
        assertThat(replayedAction.getEntityMetadata())
                .containsEntry("recovered", true)
                .containsEntry("previousExecutionId", action.getExecutionId());
    }

    @Test
    void childExecutionsKeepContainmentSeparateFromEventFlow() {
        TraceContext action =
                TraceContext.forAction(
                        TraceContext.forAgentRun("run-1", "key", "agent", "attempt-1", Map.of()),
                        "classify",
                        "input");
        TraceContext tool =
                action.childExecution("tool-1", "tool", "search", Map.of("toolCallId", "call-1"));

        assertThat(tool.getInputRunId()).isEqualTo(action.getInputRunId());
        assertThat(tool.getAgentName()).isEqualTo("agent");
        assertThat(tool.getExecutionId()).isEqualTo("tool-1");
        assertThat(tool.getParentExecutionId()).isEqualTo(action.getExecutionId());
        assertThat(tool.getEntityMetadata())
                .containsExactlyEntriesOf(Map.of("toolCallId", "call-1"));
        assertThatThrownBy(() -> action.childExecution("tool-1", "event", "OrderCreated", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> action.childExecution("run-1", "agent_run", "agent", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unnamedAgentRunUsesFallbackEntityNameAndNoParent() {
        TraceContext unnamedRun =
                TraceContext.forAgentRun("run-1", "key", null, "attempt-1", Map.of());

        assertThat(unnamedRun.getEntityName()).isEqualTo("_agent_run");
        assertThat(unnamedRun.getParentExecutionId()).isNull();
    }

    @Test
    void childExecutionRequiresAnExecutionParent() {
        TraceContext run = TraceContext.forAgentRun("run-1", "key", "agent", "attempt-1", Map.of());
        TraceContext event = TraceContext.forEvent(run, "InputEvent", "input", null, null);

        assertThatThrownBy(
                        () ->
                                event.childExecution(
                                        UUID.randomUUID().toString(), "tool", "search", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("parent execution");
    }

    @Test
    void frameworkEventCanHaveSourceReferencesWithoutAProducingExecution() {
        TraceContext context =
                TraceContext.forEvent(
                        TraceContext.forAgentRun("run-1", "key", null, "attempt-1", Map.of()),
                        "RunBegin",
                        "begin",
                        "input",
                        null);

        assertThat(context.getEntityMetadata())
                .containsEntry("upstreamEventId", "input")
                .doesNotContainKey("producerExecutionId")
                .doesNotContainKey("upstreamActionName");
        TraceContext unscoped = TraceContext.forEvent(null, "CustomEvent", "event", null, null);
        assertThat(unscoped.getInputRunId()).isNull();
        assertThat(unscoped.getEntityMetadata())
                .containsExactlyEntriesOf(Map.of("eventId", "event"));
    }

    @Test
    void restoredContextKeepsIdsAndCopiesItsMetadataMap() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("triggerEventId", "event-1");
        TraceContext context =
                TraceContext.fromExistingIds(
                        "run",
                        "key",
                        "agent",
                        "execution",
                        null,
                        "action",
                        "create_order",
                        metadata);
        metadata.put("triggerEventId", "changed");

        assertThat(context.getExecutionId()).isEqualTo("execution");
        assertThat(context.getEntityMetadata()).containsEntry("triggerEventId", "event-1");
        assertThatThrownBy(() -> context.getEntityMetadata().put("other", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
