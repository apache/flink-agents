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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.memory.LongTermMemoryOptions;
import org.apache.flink.agents.api.resource.PythonResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agents.runtime.operator.planupdate.PlanUpdateEvent;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ListStateDescriptor;
import org.apache.flink.api.common.typeutils.base.StringSerializer;
import org.apache.flink.core.fs.CloseableRegistry;
import org.apache.flink.runtime.operators.coordination.OperatorEvent;
import org.apache.flink.runtime.operators.coordination.OperatorEventGateway;
import org.apache.flink.runtime.state.DefaultOperatorStateBackendBuilder;
import org.apache.flink.runtime.state.OperatorStateBackend;
import org.apache.flink.runtime.state.StateInitializationContext;
import org.apache.flink.runtime.state.StateInitializationContextImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

class SubtaskPlanUpdateHandlerTest {
    private static final ObjectMapper JSON = JacksonMapperFactory.builder().build();

    private final PythonBridgeManager pythonBridge = new PythonBridgeManager();

    @Test
    void disabledUpdatesLeaveJobsWithoutRevisionsStateless() throws Exception {
        try (OperatorStateBackend backend = newBackend()) {
            AgentPlan initial = plan(TestActions.noopAction(), Map.of());
            List<AgentPlan> installed = new ArrayList<>();
            SubtaskPlanUpdateHandler handler = disabledHandler(0, installed);
            handler.initializeState(context(backend, false), initial);
            handler.prepareSnapshotPreBarrier(
                    1L, () -> fail("Disabled updates must not drain runs."));
            handler.snapshotState(1L);
            disabledHandler(0, installed).initializeState(context(backend, true), initial);
            assertThat(installed).isEmpty();
            assertThat(backend.getRegisteredStateNames()).isEmpty();
            assertThat(handler.isWaitingForCommit()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void restoresReplicatedPlansButOnlySubtaskZeroKeepsACopyWhenUpdatesAreDisabled(int subtaskIndex)
            throws Exception {
        try (OperatorStateBackend backend = newBackend()) {
            AgentPlan initial = new AgentPlan(Map.of());
            String json = JSON.writeValueAsString(plan(TestActions.noopAction(), Map.of()));
            ListState<String> state = revisionState(backend);
            state.update(List.of(json, json));

            List<AgentPlan> installed = new ArrayList<>();
            disabledHandler(subtaskIndex, installed)
                    .initializeState(context(backend, true), initial);
            assertThat(installed)
                    .singleElement()
                    .satisfies(plan -> assertThat(plan.getActions()).containsOnlyKeys("noop"));
            if (subtaskIndex == 0) {
                assertThat(state.get()).containsExactly(json);
            } else {
                assertThat(state.get()).isEmpty();
            }
        }
    }

    @Test
    void rejectsConflictingRevisionsBeforeWritingRestoredState() throws Exception {
        try (OperatorStateBackend backend = newBackend()) {
            AgentPlan initial = new AgentPlan(Map.of());
            String first = JSON.writeValueAsString(initial);
            String second = JSON.writeValueAsString(plan(TestActions.noopAction(), Map.of()));
            ListState<String> state = revisionState(backend);
            state.update(List.of(first, second));

            SubtaskPlanUpdateHandler handler = disabledHandler(1, new ArrayList<>());
            assertThatThrownBy(() -> handler.initializeState(context(backend, true), initial))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(state.get()).containsExactly(first, second);
        }
    }

    @Test
    void defersTimersUntilTheSnapshottedRevisionIsActivated() throws Exception {
        try (OperatorStateBackend backend = newBackend()) {
            List<String> events = new ArrayList<>();
            OperatorEventGateway gateway = event -> events.add(event.getClass().getSimpleName());
            SubtaskPlanUpdateHandler handler =
                    new SubtaskPlanUpdateHandler(
                            0,
                            plan -> true,
                            pythonBridge::requiresPythonActionExecutor,
                            (plan, matcher) -> events.add("installed"),
                            () -> events.add("watermarks"));
            AgentPlan initial = new AgentPlan(Map.of());
            handler.enableUpdates();
            handler.initializeState(context(backend, false), initial);
            String json = JSON.writeValueAsString(plan(TestActions.noopAction(), Map.of()));
            handler.handleEvent(new PlanUpdateEvent.Prepare("id", json), initial, null, gateway);
            handler.handleEvent(
                    new PlanUpdateEvent.ActivationCheckpoint("id", 2L), initial, null, gateway);

            handler.prepareSnapshotPreBarrier(1L, () -> events.add("drain"));
            handler.snapshotState(1L);
            assertThat(handler.isWaitingForCommit()).isFalse();
            assertThat(events).containsExactly("PreparationResult");

            handler.prepareSnapshotPreBarrier(2L, () -> events.add("drain"));
            assertThat(handler.isWaitingForCommit()).isTrue();
            final PlanUpdateEvent.ActivationDecision activate =
                    new PlanUpdateEvent.ActivationDecision("id", true);
            assertThatThrownBy(() -> handler.handleEvent(activate, initial, null, gateway))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("before its checkpoint snapshot");
            handler.deferTimer(() -> events.add("timer1"));
            handler.snapshotState(2L);
            handler.deferTimer(() -> events.add("timer2"));
            assertThat(events).containsExactly("PreparationResult", "drain");

            handler.handleEvent(activate, initial, null, gateway);
            assertThat(handler.isWaitingForCommit()).isFalse();
            assertThat(events)
                    .containsExactly(
                            "PreparationResult",
                            "drain",
                            "installed",
                            "timer1",
                            "timer2",
                            "watermarks",
                            "Activated");
        }
    }

    @Test
    void doesNotAcknowledgeActivationWhenResumingWatermarksFails() throws Exception {
        try (OperatorStateBackend backend = newBackend()) {
            List<OperatorEvent> replies = new ArrayList<>();
            OperatorEventGateway gateway = replies::add;
            SubtaskPlanUpdateHandler handler =
                    new SubtaskPlanUpdateHandler(
                            0,
                            plan -> true,
                            pythonBridge::requiresPythonActionExecutor,
                            (plan, matcher) -> {},
                            () -> {
                                throw new IllegalStateException("watermark failed");
                            });
            AgentPlan initial = new AgentPlan(Map.of());
            handler.enableUpdates();
            handler.initializeState(context(backend, false), initial);
            handler.handleEvent(
                    new PlanUpdateEvent.Prepare("id", JSON.writeValueAsString(initial)),
                    initial,
                    null,
                    gateway);
            handler.handleEvent(
                    new PlanUpdateEvent.ActivationCheckpoint("id", 2L), initial, null, gateway);
            handler.prepareSnapshotPreBarrier(2L, () -> {});
            handler.snapshotState(2L);

            assertThatThrownBy(
                            () ->
                                    handler.handleEvent(
                                            new PlanUpdateEvent.ActivationDecision("id", true),
                                            initial,
                                            null,
                                            gateway))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("watermark failed");
            assertThat(replies)
                    .singleElement()
                    .isInstanceOf(PlanUpdateEvent.PreparationResult.class);
        }
    }

    private SubtaskPlanUpdateHandler disabledHandler(int subtaskIndex, List<AgentPlan> installed) {
        return new SubtaskPlanUpdateHandler(
                subtaskIndex,
                plan -> true,
                pythonBridge::requiresPythonActionExecutor,
                (plan, matcher) -> installed.add(plan),
                () -> {});
    }

    @Test
    void onlyTheJobIdentifierWritesADefaultWhenStateIsEmpty() throws Exception {
        try (OperatorStateBackend backend = newBackend()) {
            StateInitializationContext fresh = context(backend, false);
            StateInitializationContext restored = context(backend, true);
            SubtaskPlanUpdateHandler handler =
                    new SubtaskPlanUpdateHandler(
                            0,
                            plan -> true,
                            pythonBridge::requiresPythonActionExecutor,
                            (plan, matcher) -> {},
                            () -> {});
            handler.enableUpdates();
            handler.initializeState(fresh, new AgentPlan(Map.of()));
            assertThat(
                            StateUtils.getSingleValueFromState(
                                    fresh, "identifier_state", String.class, "original"))
                    .isEqualTo("original");
            assertThat(revisionState(backend).get()).isEmpty();
            assertThat(
                            StateUtils.getSingleValueFromState(
                                    restored, "identifier_state", String.class, "new"))
                    .isEqualTo("original");
        }
    }

    private static ListState<String> revisionState(OperatorStateBackend backend) throws Exception {
        return backend.getUnionListState(
                new ListStateDescriptor<>("agent-plan-revision-v1", StringSerializer.INSTANCE));
    }

    private static OperatorStateBackend newBackend() throws Exception {
        return new DefaultOperatorStateBackendBuilder(
                        SubtaskPlanUpdateHandlerTest.class.getClassLoader(),
                        new ExecutionConfig(),
                        false,
                        List.of(),
                        new CloseableRegistry())
                .build();
    }

    private static StateInitializationContext context(
            OperatorStateBackend backend, boolean restored) {
        return new StateInitializationContextImpl(
                restored ? 1L : null, backend, null, List.of(), List.of());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsRestoringAPlanWithDifferentPythonRuntimeRequirements(boolean initiallyPython)
            throws Exception {
        AgentPlan javaPlan = plan(TestActions.noopAction(), Map.of());
        AgentPlan pythonPlan = plan(pythonAction(), Map.of());
        AgentPlan current = initiallyPython ? pythonPlan : javaPlan;
        String replacement = JSON.writeValueAsString(initiallyPython ? javaPlan : pythonPlan);

        try (OperatorStateBackend backend = newBackend()) {
            ListState<String> state = revisionState(backend);
            state.add(replacement);
            List<AgentPlan> installed = new ArrayList<>();
            SubtaskPlanUpdateHandler handler = disabledHandler(1, installed);

            assertThatThrownBy(() -> handler.initializeState(context(backend, true), current))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Python action runtime");
            assertThat(installed).isEmpty();
            assertThat(state.get()).containsExactly(replacement);
        }
    }

    @Test
    void allowsRemovingTheLastPythonActionWhenAResourceStillRequiresPython() throws Exception {
        ResourceProvider model =
                new PythonResourceProvider(
                        "model",
                        ResourceType.CHAT_MODEL,
                        new PythonResourceDescriptor("test.module", "Model", Map.of()));
        Map<ResourceType, Map<String, ResourceProvider>> resources =
                Map.of(ResourceType.CHAT_MODEL, Map.of("model", model));
        AgentPlan current = plan(pythonAction(), resources);
        AgentPlan replacement = plan(TestActions.noopAction(), resources);

        try (OperatorStateBackend backend = newBackend()) {
            revisionState(backend).add(JSON.writeValueAsString(replacement));
            List<AgentPlan> installed = new ArrayList<>();
            disabledHandler(0, installed).initializeState(context(backend, true), current);
            assertThat(installed)
                    .singleElement()
                    .satisfies(plan -> assertThat(plan.getActions()).containsOnlyKeys("noop"));
        }
    }

    @Test
    void restoresAPlanWithoutPythonActionsWhenMem0StillRequiresPython() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(LongTermMemoryOptions.Mem0.CHAT_MODEL_SETUP, "chat");
        config.set(LongTermMemoryOptions.Mem0.EMBEDDING_MODEL_SETUP, "embedding");
        config.set(LongTermMemoryOptions.Mem0.VECTOR_STORE, "store");
        AgentPlan initial = new AgentPlan(Map.of("python", pythonAction()), Map.of(), config);
        AgentPlan saved = new AgentPlan(Map.of(), Map.of(), config);

        try (OperatorStateBackend backend = newBackend()) {
            revisionState(backend).add(JSON.writeValueAsString(saved));
            List<AgentPlan> installed = new ArrayList<>();
            disabledHandler(0, installed).initializeState(context(backend, true), initial);
            assertThat(installed)
                    .singleElement()
                    .satisfies(plan -> assertThat(plan.getActions()).isEmpty());
            assertThat(pythonBridge.isInitialized()).isFalse();
        }
    }

    private static Action pythonAction() throws Exception {
        return new Action(
                "python", new PythonFunction("test.module", "run"), List.of(InputEvent.EVENT_TYPE));
    }

    private static AgentPlan plan(
            Action action, Map<ResourceType, Map<String, ResourceProvider>> resources) {
        return new AgentPlan(Map.of(action.getName(), action), resources);
    }
}
