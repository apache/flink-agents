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
import org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.ActionStateReuseMode;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateKeyEncoder;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateReuseException;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateStore;
import org.apache.flink.agenticstreams.runtime.actionstate.FlussActionStateStore;
import org.apache.flink.agenticstreams.runtime.actionstate.InMemoryActionStateStore;
import org.apache.flink.agenticstreams.runtime.actionstate.KafkaActionStateStore;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ListStateDescriptor;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.api.common.state.ValueStateDescriptor;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.api.common.typeutils.base.LongSerializer;
import org.apache.flink.runtime.state.KeyedStateBackend;
import org.apache.flink.runtime.state.KeyedStateFunction;
import org.apache.flink.runtime.state.OperatorStateBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.BACKEND;
import static org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.REUSE_MODE;
import static org.apache.flink.agenticstreams.runtime.utils.TestEvents.occurrence;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Contract tests for {@link DurableExecutionManager}. */
class DurableExecutionManagerTest {

    @Test
    void defaultKafkaStoreUsesProvidedKeySerializerAndMaxParallelism() throws Exception {
        int maxParallelism = 128;
        AgentConfiguration config = new AgentConfiguration();
        config.set(BACKEND, "kafka");
        AtomicReference<ActionStateKeyEncoder> capturedEncoder = new AtomicReference<>();

        try (MockedConstruction<KafkaActionStateStore> stores =
                mockConstruction(
                        KafkaActionStateStore.class,
                        (store, context) ->
                                capturedEncoder.set(
                                        (ActionStateKeyEncoder) context.arguments().get(1)))) {
            DurableExecutionManager manager = new DurableExecutionManager(null);

            manager.maybeInitActionStateStore(config, maxParallelism, LongSerializer.INSTANCE);

            assertThat(stores.constructed()).hasSize(1);
            assertThat(manager.getActionStateStore()).isSameAs(stores.constructed().get(0));
            Action action = TestActions.noopAction();
            Event event = occurrence(new InputEvent(1L));
            String actual = capturedEncoder.get().generateKey(1L, 0L, action, event);
            String expected =
                    new ActionStateKeyEncoder(maxParallelism, LongSerializer.INSTANCE)
                            .generateKey(1L, 0L, action, event);
            assertThat(actual).isEqualTo(expected);

            manager.close();
        }
    }

    @Test
    void selectsBackendIgnoringCase() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        try (MockedConstruction<KafkaActionStateStore> kafka =
                        mockConstruction(KafkaActionStateStore.class);
                MockedConstruction<FlussActionStateStore> fluss =
                        mockConstruction(FlussActionStateStore.class);
                DurableExecutionManager kafkaManager = new DurableExecutionManager(null);
                DurableExecutionManager flussManager = new DurableExecutionManager(null)) {
            config.set(BACKEND, "KaFkA");
            kafkaManager.maybeInitActionStateStore(config, 128, LongSerializer.INSTANCE);
            assertThat(kafkaManager.getActionStateStore()).isSameAs(kafka.constructed().get(0));

            config.set(BACKEND, "FlUsS");
            flussManager.maybeInitActionStateStore(config, 128, LongSerializer.INSTANCE);
            assertThat(flussManager.getActionStateStore()).isSameAs(fluss.constructed().get(0));
        }
    }

    @Test
    void rejectsUnknownBackendInsteadOfDisablingDurableExecution() {
        DurableExecutionManager manager = new DurableExecutionManager(null);
        AgentConfiguration config = new AgentConfiguration();
        config.set(BACKEND, "kafak");
        assertThatThrownBy(
                        () ->
                                manager.maybeInitActionStateStore(
                                        config, 128, LongSerializer.INSTANCE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action-state-store.backend")
                .hasMessageContaining("kafak");
    }

    @Test
    void reuseModeIsReadOnlyWhenAStoreIsInUse() throws Exception {
        AgentConfiguration config =
                new AgentConfiguration(Map.of(REUSE_MODE.getKey(), "NOT_A_MODE"));

        try (DurableExecutionManager withoutStore = new DurableExecutionManager(null);
                DurableExecutionManager withStore =
                        new DurableExecutionManager(new InMemoryActionStateStore(true))) {
            withoutStore.maybeInitActionStateStore(config, 128, LongSerializer.INSTANCE);
            assertThat(withoutStore.hasDurableStore()).isFalse();

            assertThatThrownBy(
                            () ->
                                    withStore.maybeInitActionStateStore(
                                            config, 128, LongSerializer.INSTANCE))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("STRICT, BEST_EFFORT");
        }
    }

    @Test
    void noStoreModeMakesAllMaybeOperationsNoOp() throws Exception {
        DurableExecutionManager dem = new DurableExecutionManager(null);
        // No BACKEND set → no default store should be created.
        dem.maybeInitActionStateStore(new AgentConfiguration(), 128, mock(TypeSerializer.class));

        assertThat(dem.hasDurableStore()).isFalse();
        assertThat(dem.getActionStateStore()).isNull();

        Action action = TestActions.noopAction();
        Event event = occurrence(new InputEvent(0L));

        // Every maybe* method must be a silent no-op.
        assertThat(dem.maybeGetActionState("k", 0L, action, event)).isNull();
        dem.maybeInitActionState("k", 0L, action, event);
        dem.notifyCheckpointComplete(1L);
        dem.snapshotState(null, 1L);
        dem.close();
    }

    @Test
    void setupDurableExecutionContextPinsFreshContext() {
        InMemoryActionStateStore store = new InMemoryActionStateStore(false);
        DurableExecutionManager manager = new DurableExecutionManager(store);
        Action action = TestActions.noopAction();
        Event event = occurrence(new InputEvent(1L));
        ActionTask task = new JavaActionTask("key", event, action, 1L);
        RunnerContextImpl runnerContext =
                new RunnerContextImpl(
                        null,
                        () -> {},
                        new AgentPlan(new HashMap<>(), new HashMap<>()),
                        null,
                        "job",
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        task.setRunnerContext(runnerContext);

        manager.setupDurableExecutionContext(task, new ActionState(event), 0L);

        assertThat(manager.getDurableContext(task))
                .isSameAs(task.getRunnerContext().getDurableExecutionContext());
    }

    @Test
    @SuppressWarnings("unchecked")
    void noStoreModeSnapshotAndNotifyKeepCheckpointMapEmpty() throws Exception {
        DurableExecutionManager dem = new DurableExecutionManager(null);
        KeyedStateBackend<Object> backend = mock(KeyedStateBackend.class);

        // Cycle 1: snapshot + notify with null store. The snapshot-side guard must short-circuit
        // before any backend access, and the cleanup-side guard must leave the map untouched.
        dem.snapshotState(backend, 1L);
        assertThat(dem.getCheckpointIdToSeqNums()).isEmpty();
        verifyNoInteractions(backend);
        dem.notifyCheckpointComplete(1L);
        assertThat(dem.getCheckpointIdToSeqNums()).isEmpty();

        // Cycle 2: confirm the invariant holds across multiple checkpoints.
        dem.snapshotState(backend, 2L);
        assertThat(dem.getCheckpointIdToSeqNums()).isEmpty();
        verifyNoInteractions(backend);
        dem.notifyCheckpointComplete(2L);
        assertThat(dem.getCheckpointIdToSeqNums()).isEmpty();

        dem.close();
    }

    @Test
    void withInjectedStorePersistsTaskResult() throws Exception {
        InMemoryActionStateStore store = new InMemoryActionStateStore(false);
        DurableExecutionManager dem = new DurableExecutionManager(store);

        assertThat(dem.hasDurableStore()).isTrue();
        assertThat(dem.getActionStateStore()).isSameAs(store);

        Action action = TestActions.noopAction();
        Event event = occurrence(new InputEvent(42L));
        String key = "key-1";
        long seq = 0L;

        // First call seeds an initial ActionState in the store.
        dem.maybeInitActionState(key, seq, action, event);
        assertThat(store.getKeyedActionStates()).containsKey(key);
        assertThat(dem.maybeGetActionState(key, seq, action, event)).isNotNull();

        // Build a finished task result with one output event; verify persist folds it into state.
        Event outEvent = occurrence(new OutputEvent(99L));
        RunnerContextImpl context = mock(RunnerContextImpl.class);
        when(context.getSensoryMemoryUpdates()).thenReturn(List.of());
        when(context.getShortTermMemoryUpdates()).thenReturn(List.of());

        ActionTask.ActionTaskResult finishedResult = mock(ActionTask.ActionTaskResult.class);
        when(finishedResult.isFinished()).thenReturn(true);
        when(finishedResult.getOutputEvents()).thenReturn(List.of(outEvent));

        dem.maybePersistTaskResult(key, seq, action, event, context, finishedResult);

        ActionState persisted = dem.maybeGetActionState(key, seq, action, event);
        assertThat(persisted).isNotNull();
        assertThat(persisted.getOutputEvents()).contains(outEvent);
        assertThat(persisted.isCompleted()).isTrue();
        verify(context).clearDurableExecutionContext();

        dem.close();
    }

    /**
     * Verifies {@code snapshotState} captures the per-key sequence numbers returned by the keyed
     * state backend and records them under the given checkpoint id.
     */
    @Test
    @SuppressWarnings("unchecked")
    void snapshotCapturesKeySequenceNumbers() throws Exception {
        ActionStateStore store = mock(ActionStateStore.class);
        DurableExecutionManager dem = new DurableExecutionManager(store);
        OperatorStateBackend opBackend = mock(OperatorStateBackend.class);
        ListState<Object> markerState = mock(ListState.class);
        when(opBackend.getUnionListState(any(ListStateDescriptor.class))).thenReturn(markerState);
        dem.initRecoveryMarkerState(opBackend);
        when(store.getRecoveryMarker(Map.of("k1", 10L, "k2", 20L)))
                .thenAnswer(
                        invocation -> {
                            assertThat(dem.getCheckpointIdToSeqNums()).isEmpty();
                            return "test-marker";
                        });

        KeyedStateBackend<Object> backend = mock(KeyedStateBackend.class);
        doAnswer(
                        invocation -> {
                            KeyedStateFunction<Object, ValueState<Long>> function =
                                    invocation.getArgument(3);
                            ValueState<Long> state1 = mock(ValueState.class);
                            when(state1.value()).thenReturn(10L);
                            ValueState<Long> state2 = mock(ValueState.class);
                            when(state2.value()).thenReturn(20L);
                            function.process("k1", state1);
                            function.process("k2", state2);
                            function.process("no-boundary", mock(ValueState.class));
                            return null;
                        })
                .when(backend)
                .applyToAllKeys(any(), any(), any(), any());

        dem.snapshotState(backend, 1000L);

        assertThat(dem.getCheckpointIdToSeqNums())
                .containsOnlyKeys(1000L)
                .extractingByKey(1000L)
                .asInstanceOf(
                        org.assertj.core.api.InstanceOfAssertFactories.map(
                                Object.class, Long.class))
                .containsEntry("k1", 10L)
                .containsEntry("k2", 20L)
                .hasSize(2);
        verify(store).getRecoveryMarker(Map.of("k1", 10L, "k2", 20L));
        verify(markerState).update(List.of("test-marker"));

        dem.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void failedSnapshotDoesNotRegisterPruningBoundaries(boolean failMarkerUpdate) throws Exception {
        ActionStateStore store = mock(ActionStateStore.class);
        DurableExecutionManager dem = new DurableExecutionManager(store);
        KeyedStateBackend<Object> backend = mock(KeyedStateBackend.class);
        stubApplyToAllKeysSingle(backend, "key", 1L);
        OperatorStateBackend opBackend = mock(OperatorStateBackend.class);
        ListState<Object> markerState = mock(ListState.class);
        when(opBackend.getUnionListState(any(ListStateDescriptor.class))).thenReturn(markerState);
        dem.initRecoveryMarkerState(opBackend);
        when(store.getRecoveryMarker(Map.of("key", 1L))).thenReturn("marker-1");
        dem.snapshotState(backend, 1L);

        stubApplyToAllKeysSingle(backend, "key", 2L);
        if (failMarkerUpdate) {
            when(store.getRecoveryMarker(Map.of("key", 2L))).thenReturn("marker-2");
            doThrow(new IOException("marker update failed"))
                    .when(markerState)
                    .update(List.of("marker-2"));
        } else {
            when(store.getRecoveryMarker(Map.of("key", 2L)))
                    .thenThrow(new RuntimeException("refresh failed"));
        }

        assertThatThrownBy(() -> dem.snapshotState(backend, 2L)).hasMessageContaining("failed");
        assertThat(dem.getCheckpointIdToSeqNums()).containsOnlyKeys(1L);
        assertThat(dem.getCheckpointIdToSeqNums().get(1L))
                .containsExactlyEntriesOf(Map.of("key", 1L));
        if (!failMarkerUpdate) {
            verify(markerState, never()).update(List.of("marker-2"));
        }
        dem.notifyCheckpointAborted(2L);
        verify(store, never()).pruneState(any(), anyLong());
        dem.notifyCheckpointComplete(1L);
        verify(store).pruneState("key", 1L);
        dem.close();
    }

    /**
     * Verifies {@code notifyCheckpointComplete} prunes every captured key for the notified
     * checkpoint, leaves entries captured for other checkpoints intact, and removes the notified
     * checkpoint's map entry. Combines the multi-key (loop body) and multi-checkpoint (selectivity)
     * concerns into one stronger test.
     */
    @Test
    void notifyPrunesNotifiedCheckpointAndPreservesOthers() throws Exception {
        InMemoryActionStateStore store = new InMemoryActionStateStore(true);
        DurableExecutionManager dem = new DurableExecutionManager(store);

        Action action = TestActions.noopAction();
        // Seed the store with state for three keys.
        dem.maybeInitActionState("k1", 10L, action, occurrence(new InputEvent(1L)));
        dem.maybeInitActionState("k2", 20L, action, occurrence(new InputEvent(2L)));
        dem.maybeInitActionState("k3", 30L, action, occurrence(new InputEvent(3L)));
        assertThat(store.getKeyedActionStates()).containsKeys("k1", "k2", "k3");

        // Record captured sequence numbers: checkpoint 1000 covers {k1, k2}, checkpoint 1001
        // covers {k3}. Use the @VisibleForTesting seam to install the snapshot directly.
        Map<Object, Long> ckpt1000 = new HashMap<>();
        ckpt1000.put("k1", 10L);
        ckpt1000.put("k2", 20L);
        Map<Object, Long> ckpt1001 = new HashMap<>();
        ckpt1001.put("k3", 30L);
        dem.getCheckpointIdToSeqNums().put(1000L, ckpt1000);
        dem.getCheckpointIdToSeqNums().put(1001L, ckpt1001);

        dem.notifyCheckpointComplete(1000L);

        // InMemoryActionStateStore.pruneState (lines 67–71) ignores the seqNum and removes the
        // whole key. The notified checkpoint's keys (k1, k2) are pruned; k3 — captured under a
        // different checkpoint — must remain. The notified checkpoint's map entry is removed;
        // entries for other checkpoints stay.
        assertThat(store.getKeyedActionStates())
                .doesNotContainKey("k1")
                .doesNotContainKey("k2")
                .containsKey("k3");
        assertThat(dem.getCheckpointIdToSeqNums()).doesNotContainKey(1000L).containsKey(1001L);

        dem.close();
    }

    /**
     * Verifies {@code handleRecovery} reads markers from the operator state backend and forwards
     * them to {@code store.rebuildState(...)}.
     */
    @Test
    @SuppressWarnings("unchecked")
    void handleRecoveryCallsRebuildState() throws Exception {
        InMemoryActionStateStore spyStore = spy(new InMemoryActionStateStore(true));
        DurableExecutionManager dem = new DurableExecutionManager(spyStore);

        OperatorStateBackend opBackend = mock(OperatorStateBackend.class);
        ListState<Object> markerState = mock(ListState.class);
        when(opBackend.getUnionListState(any(ListStateDescriptor.class))).thenReturn(markerState);
        when(markerState.get()).thenReturn(List.of("test-marker"));

        dem.handleRecovery(opBackend, null);

        // InMemoryActionStateStore.rebuildState is a no-op (lines 62–64), so state mutation is
        // not observable here — the test verifies the call contract only.
        verify(spyStore).rebuildState(List.of("test-marker"));

        dem.close();
    }

    @Test
    void strictReuseModeFailsRestoreWhenStoreRecordsCannotBeReused() throws Exception {
        ActionStateReuseException reuseFailure =
                new ActionStateReuseException("requested offset is outside the available range");
        InMemoryActionStateStore store = spy(new InMemoryActionStateStore(true));
        doThrow(reuseFailure).when(store).rebuildState(any());
        DurableExecutionManager dem = new DurableExecutionManager(store);
        dem.maybeInitActionStateStore(new AgentConfiguration(), 128, LongSerializer.INSTANCE);

        assertThatThrownBy(() -> dem.handleRecovery(recoveryBackend("marker"), null))
                .isInstanceOf(ActionStateReuseException.class)
                .hasMessageContaining("action-state-store.reuse-mode is STRICT")
                .hasMessageContaining("action-state-store.reuse-mode set to BEST_EFFORT")
                .hasCause(reuseFailure);

        dem.close();
    }

    @Test
    void bestEffortReuseModeContinuesRestoreWhenStoreRecordsCannotBeReused() throws Exception {
        InMemoryActionStateStore store = spy(new InMemoryActionStateStore(true));
        doThrow(new ActionStateReuseException("recovery marker topic ID differs"))
                .when(store)
                .rebuildState(any());
        AgentConfiguration config = new AgentConfiguration();
        config.set(REUSE_MODE, ActionStateReuseMode.BEST_EFFORT);
        DurableExecutionManager dem = new DurableExecutionManager(store);
        dem.maybeInitActionStateStore(config, 128, LongSerializer.INSTANCE);

        dem.handleRecovery(recoveryBackend("marker"), null);

        verify(store).rebuildState(List.of("marker"));
        assertThat(dem.hasDurableStore()).isTrue();

        dem.close();
    }

    @ParameterizedTest
    @EnumSource(ActionStateReuseMode.class)
    void otherRebuildFailuresFailRestoreInEveryReuseMode(ActionStateReuseMode mode)
            throws Exception {
        // The parent type of ActionStateReuseException, so only the dedicated type is tolerated.
        IllegalStateException otherFailure =
                new IllegalStateException(
                        "Cleanup control topic contains a boundary for another Kafka topic");
        InMemoryActionStateStore store = spy(new InMemoryActionStateStore(true));
        doThrow(otherFailure).when(store).rebuildState(any());
        AgentConfiguration config = new AgentConfiguration();
        config.set(REUSE_MODE, mode);
        DurableExecutionManager dem = new DurableExecutionManager(store);
        dem.maybeInitActionStateStore(config, 128, LongSerializer.INSTANCE);

        assertThatThrownBy(() -> dem.handleRecovery(recoveryBackend("marker"), null))
                .isSameAs(otherFailure);

        dem.close();
    }

    @SuppressWarnings("unchecked")
    private static OperatorStateBackend recoveryBackend(Object... markers) throws Exception {
        OperatorStateBackend opBackend = mock(OperatorStateBackend.class);
        ListState<Object> markerState = mock(ListState.class);
        when(opBackend.getUnionListState(any(ListStateDescriptor.class))).thenReturn(markerState);
        when(markerState.get()).thenReturn(List.of(markers));
        return opBackend;
    }

    @Test
    void notifyAbortedRemovesEntryWithoutPruning() throws Exception {
        // Use a cleanup-enabled in-memory store so pruning would be observable if it
        // (incorrectly) fired on abort. doCleanup=true makes pruneState remove the keyed entry
        // from getKeyedActionStates().
        InMemoryActionStateStore store = new InMemoryActionStateStore(true);
        DurableExecutionManager dem = new DurableExecutionManager(store);

        Action action = TestActions.noopAction();
        Event event = occurrence(new InputEvent(1L));
        String key = "key-a";
        long seq = 7L;
        long checkpointId = 1L;

        // Seed durable state for the key/seq pair.
        dem.maybeInitActionState(key, seq, action, event);
        assertThat(store.getKeyedActionStates()).containsKey(key);

        // Snapshot the per-key sequence number for this checkpoint. Stub the backend so that
        // applyToAllKeys invokes the provided KeyedStateFunction once with our seeded key and a
        // ValueState that returns the seeded sequence number.
        @SuppressWarnings("unchecked")
        KeyedStateBackend<Object> backend = mock(KeyedStateBackend.class);
        stubApplyToAllKeysSingle(backend, key, seq);
        dem.snapshotState(backend, checkpointId);
        assertThat(dem.getCheckpointIdToSeqNums()).containsKey(checkpointId);

        // Abort the checkpoint.
        dem.notifyCheckpointAborted(checkpointId);

        // The in-memory tracking entry is released.
        assertThat(dem.getCheckpointIdToSeqNums()).doesNotContainKey(checkpointId);
        // The durable state was NOT pruned — the key is still present in the store.
        assertThat(store.getKeyedActionStates()).containsKey(key);

        dem.close();
    }

    @Test
    void completedAndAbortedInterleavedKeepsInFlightEntries() throws Exception {
        // doCleanup=true so a completed checkpoint's pruneState calls are observable as a
        // disappearance from getKeyedActionStates().
        InMemoryActionStateStore store = new InMemoryActionStateStore(true);
        DurableExecutionManager dem = new DurableExecutionManager(store);

        Action action = TestActions.noopAction();
        Event eventA = occurrence(new InputEvent(1L));
        Event eventB = occurrence(new InputEvent(2L));
        Event eventC = occurrence(new InputEvent(3L));
        String keyA = "key-a";
        String keyB = "key-b";
        String keyC = "key-c";

        // Seed durable state for three distinct keys, one per upcoming checkpoint.
        dem.maybeInitActionState(keyA, 10L, action, eventA);
        dem.maybeInitActionState(keyB, 20L, action, eventB);
        dem.maybeInitActionState(keyC, 30L, action, eventC);
        assertThat(store.getKeyedActionStates()).containsKeys(keyA, keyB, keyC);

        // Snapshot three checkpoints. Each snapshot is stubbed to record exactly one key with its
        // seeded sequence number, so the per-checkpoint map is fully deterministic.
        @SuppressWarnings("unchecked")
        KeyedStateBackend<Object> backendA = mock(KeyedStateBackend.class);
        stubApplyToAllKeysSingle(backendA, keyA, 10L);
        dem.snapshotState(backendA, 1L);

        @SuppressWarnings("unchecked")
        KeyedStateBackend<Object> backendB = mock(KeyedStateBackend.class);
        stubApplyToAllKeysSingle(backendB, keyB, 20L);
        dem.snapshotState(backendB, 2L);

        @SuppressWarnings("unchecked")
        KeyedStateBackend<Object> backendC = mock(KeyedStateBackend.class);
        stubApplyToAllKeysSingle(backendC, keyC, 30L);
        dem.snapshotState(backendC, 3L);

        assertThat(dem.getCheckpointIdToSeqNums()).containsKeys(1L, 2L, 3L);

        // Complete checkpoint 1 (prunes keyA) and abort checkpoint 2 (releases entry without
        // pruning keyB). Checkpoint 3 stays in-flight.
        dem.notifyCheckpointComplete(1L);
        dem.notifyCheckpointAborted(2L);

        // Only the in-flight checkpoint entry remains.
        assertThat(dem.getCheckpointIdToSeqNums()).containsOnlyKeys(3L);

        // Completed checkpoint's durable state was pruned away.
        assertThat(store.getKeyedActionStates()).doesNotContainKey(keyA);
        // Aborted checkpoint's durable state is untouched.
        assertThat(store.getKeyedActionStates()).containsKey(keyB);
        // In-flight checkpoint's durable state is untouched.
        assertThat(store.getKeyedActionStates()).containsKey(keyC);

        dem.close();
    }

    @Test
    void noStoreModeNotifyCheckpointAbortedIsNoOp() {
        DurableExecutionManager dem = new DurableExecutionManager(null);

        // Should not throw and should not populate any per-checkpoint map entries.
        dem.notifyCheckpointAborted(42L);

        assertThat(dem.getCheckpointIdToSeqNums()).isEmpty();
    }

    /**
     * Stubs {@code backend.applyToAllKeys(...)} to invoke the supplied {@link KeyedStateFunction}
     * exactly once with the given key and a {@link ValueState} mock that returns the given sequence
     * number. This mirrors the per-key iteration shape used by {@link
     * DurableExecutionManager#snapshotState}.
     */
    @SuppressWarnings("unchecked")
    private static void stubApplyToAllKeysSingle(
            KeyedStateBackend<Object> backend, Object key, long sequenceNumber) throws Exception {
        ValueState<Long> valueState = mock(ValueState.class);
        when(valueState.value()).thenReturn(sequenceNumber);
        doAnswer(
                        invocation -> {
                            KeyedStateFunction<Object, ValueState<Long>> function =
                                    invocation.getArgument(3);
                            function.process(key, valueState);
                            return null;
                        })
                .when(backend)
                .applyToAllKeys(any(), any(), any(ValueStateDescriptor.class), any());
    }
}
