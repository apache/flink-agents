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
package org.apache.flink.agents.runtime.operator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.runtime.operator.planupdate.PlanUpdateEvent;
import org.apache.flink.runtime.executiongraph.ExecutionAttemptID;
import org.apache.flink.runtime.jobgraph.OperatorID;
import org.apache.flink.runtime.messages.Acknowledge;
import org.apache.flink.runtime.operators.coordination.OperatorCoordinator.Context;
import org.apache.flink.runtime.operators.coordination.OperatorCoordinator.SubtaskGateway;
import org.apache.flink.util.SerializedValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ActionExecutionOperatorCoordinatorTest {
    private final Context context = mock(Context.class);
    private final ActionExecutionOperatorCoordinator coordinator =
            new ActionExecutionOperatorCoordinator(context, true);
    private final SubtaskGateway first = gateway();
    private final SubtaskGateway second = gateway();

    @BeforeEach
    void startAttempts() {
        when(context.currentParallelism()).thenReturn(2);
        coordinator.executionAttemptReady(0, 0, first);
        coordinator.executionAttemptReady(1, 0, second);
    }

    @Test
    void rejectsEnablingUpdatesWithoutTheVersionSpecificDistribution() {
        final ActionExecutionOperatorCoordinator.Provider provider =
                new ActionExecutionOperatorCoordinator.Provider(new OperatorID(), true);
        assertThatThrownBy(() -> provider.create(context))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "AgentPlan updates require Flink with external operator coordination and a matching Flink Agents distribution.");
    }

    @Test
    void selectsActivationCheckpointAfterAllCurrentAttemptsPrepare() throws Exception {
        final String id = submit().path("planId").asText();
        coordinator.handleEventFromOperator(0, 0, new PlanUpdateEvent.PreparationResult(id, null));
        coordinator.handleEventFromOperator(1, 1, new PlanUpdateEvent.PreparationResult(id, null));
        assertThat(checkpoint(1L)).isEmpty();

        coordinator.handleEventFromOperator(1, 0, new PlanUpdateEvent.PreparationResult(id, null));
        assertThat(new String(checkpoint(2L), StandardCharsets.US_ASCII)).isEqualTo(id);
        coordinator.notifyCheckpointComplete(1L);
        assertThat(status().path("activePlanId").isNull()).isTrue();
        coordinator.notifyCheckpointComplete(2L);
        assertThat(status().path("activePlanId").isNull()).isTrue();
        assertThat(status().path("committedPlanId").asText()).isEqualTo(id);
        coordinator.handleEventFromOperator(0, 0, new PlanUpdateEvent.Activated(id));
        coordinator.handleEventFromOperator(1, 0, new PlanUpdateEvent.Activated(id));
        assertThat(status().path("activePlanId").asText()).isEqualTo(id);
        assertThat(status().has("pendingPlanId")).isFalse();

        final ArgumentCaptor<PlanUpdateEvent> capture =
                ArgumentCaptor.forClass(PlanUpdateEvent.class);
        verify(second, times(3)).sendEvent(capture.capture());
        assertThat(capture.getAllValues())
                .extracting(Object::getClass)
                .containsExactly(
                        PlanUpdateEvent.Prepare.class,
                        PlanUpdateEvent.ActivationCheckpoint.class,
                        PlanUpdateEvent.ActivationDecision.class);
        assertThat(capture.getAllValues().get(1))
                .isInstanceOfSatisfying(
                        PlanUpdateEvent.ActivationCheckpoint.class,
                        event -> assertThat(event.getCheckpointId()).isEqualTo(2));
        assertThat(capture.getValue())
                .isInstanceOfSatisfying(
                        PlanUpdateEvent.ActivationDecision.class,
                        event -> assertThat(event.shouldActivate()).isTrue());
    }

    @Test
    void conflictingSubmissionDoesNotReplaceOrQueueBehindThePendingPlan() throws Exception {
        final String id = submit().path("planId").asText();
        assertThat(submit().path("planId").asText()).isEqualTo(id);
        final String other = "{\"operation\":\"submit\",\"plan\":{\"actions\":{\"other\":{}}}}";
        final ObjectMapper mapper = new ObjectMapper();
        final JsonNode conflict = mapper.readTree(coordinator.handlePlanUpdateRequest(other));
        assertThat(conflict.path("rejection").asText()).isEqualTo("UPDATE_IN_PROGRESS");
        assertThat(conflict.has("planId")).isFalse();
        assertThat(status().path("pendingPlanId").asText()).isEqualTo(id);
        verify(first).sendEvent(any());
        verify(second).sendEvent(any());

        coordinator.handleEventFromOperator(
                0, 0, new PlanUpdateEvent.PreparationResult(id, "invalid plan"));
        assertThat(status().path("phase").asText()).isEqualTo("IDLE");
        assertThat(status().path("rejectedPlanId").asText()).isEqualTo(id);

        final JsonNode retry = mapper.readTree(coordinator.handlePlanUpdateRequest(other));
        assertThat(retry.path("planId").asText()).isNotEmpty().isNotEqualTo(id);
        assertThat(status().path("pendingPlanId")).isEqualTo(retry.path("planId"));
        assertThat(status().has("rejectedPlanId")).isFalse();
    }

    @Test
    void rejectedPreparationDoesNotSelectACheckpoint() throws Exception {
        final String id = submit().path("planId").asText();
        coordinator.handleEventFromOperator(
                1, 0, new PlanUpdateEvent.PreparationResult(id, "invalid plan"));

        assertThat(status().path("rejectedPlanId").asText()).isEqualTo(id);
        assertThat(checkpoint(1L)).isEmpty();
        final ArgumentCaptor<PlanUpdateEvent> capture =
                ArgumentCaptor.forClass(PlanUpdateEvent.class);
        verify(first, times(2)).sendEvent(capture.capture());
        assertThat(capture.getValue())
                .isInstanceOfSatisfying(
                        PlanUpdateEvent.ActivationDecision.class,
                        event -> assertThat(event.shouldActivate()).isFalse());
    }

    @Test
    void abortingAnActivationCheckpointRequestsFullRecovery() throws Exception {
        final String id = submit().path("planId").asText();
        for (int subtask : List.of(0, 1)) {
            coordinator.handleEventFromOperator(
                    subtask, 0, new PlanUpdateEvent.PreparationResult(id, null));
        }
        assertThat(checkpoint(1L)).isNotEmpty();

        coordinator.notifyCheckpointAborted(1L);
        coordinator.subtaskReset(0, 0L);
        verify(context, times(1)).failJob(any());

        coordinator.resetToCheckpoint(0L, new byte[0]);
        assertThat(status().path("activePlanId").isNull()).isTrue();
        assertThat(status().has("pendingPlanId")).isFalse();
    }

    @Test
    void checkpointsTheRestoredPlanIdWhileUpdatesAreDisabled() throws Exception {
        final String id = submit().path("planId").asText();
        for (int subtask : List.of(0, 1)) {
            coordinator.handleEventFromOperator(
                    subtask, 0, new PlanUpdateEvent.PreparationResult(id, null));
        }
        final byte[] snapshot = checkpoint(1L);

        final var disabled = new ActionExecutionOperatorCoordinator(context, false);
        disabled.resetToCheckpoint(1L, snapshot);
        final CompletableFuture<byte[]> disabledCheckpoint = new CompletableFuture<>();
        disabled.checkpointCoordinator(2L, disabledCheckpoint);

        final var reenabled = new ActionExecutionOperatorCoordinator(context, true);
        reenabled.resetToCheckpoint(2L, disabledCheckpoint.join());
        final JsonNode status =
                new ObjectMapper()
                        .readTree(reenabled.handlePlanUpdateRequest("{\"operation\":\"status\"}"));
        assertThat(status.path("activePlanId").asText()).isEqualTo(id);
        assertThat(status.has("pendingPlanId")).isFalse();
    }

    @Test
    void serializesPlanJsonLargerThanWriteUtfCanCarry() throws Exception {
        final String planJson =
                "{\"actions\":{},\"config\":{\"conf_data\":{\"value\":\""
                        + "x".repeat(70 * 1024)
                        + "\"}}}";
        final PlanUpdateEvent.Prepare copy =
                new SerializedValue<>(new PlanUpdateEvent.Prepare("plan", planJson))
                        .deserializeValue(getClass().getClassLoader());
        assertThat(copy.getPlanId()).isEqualTo("plan");
        assertThat(copy.getPlanJson()).isEqualTo(planJson);
    }

    private JsonNode submit() throws Exception {
        return new ObjectMapper()
                .readTree(
                        coordinator.handlePlanUpdateRequest(
                                "{\"operation\":\"submit\",\"plan\":{\"actions\":{}}}"));
    }

    private JsonNode status() throws Exception {
        return new ObjectMapper()
                .readTree(coordinator.handlePlanUpdateRequest("{\"operation\":\"status\"}"));
    }

    private byte[] checkpoint(long id) {
        final CompletableFuture<byte[]> result = new CompletableFuture<>();
        coordinator.checkpointCoordinator(id, result);
        return result.join();
    }

    private static SubtaskGateway gateway() {
        final SubtaskGateway gateway = mock(SubtaskGateway.class);
        when(gateway.getExecution()).thenReturn(mock(ExecutionAttemptID.class));
        when(gateway.sendEvent(any()))
                .thenReturn(CompletableFuture.completedFuture(Acknowledge.get()));
        return gateway;
    }
}
