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
import org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.ActionStateReuseMode;
import org.apache.flink.agenticstreams.api.context.MemoryUpdate;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.plan.utils.CancellationUtils;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateKeyEncoder;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateReuseException;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateStore;
import org.apache.flink.agenticstreams.runtime.actionstate.FlussActionStateStore;
import org.apache.flink.agenticstreams.runtime.actionstate.KafkaActionStateStore;
import org.apache.flink.agenticstreams.runtime.actionstate.RecoveryMarkerState;
import org.apache.flink.agenticstreams.runtime.context.ActionStatePersister;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.api.common.functions.RuntimeContext;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.api.common.state.ValueStateDescriptor;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.runtime.state.KeyedStateBackend;
import org.apache.flink.runtime.state.OperatorStateBackend;
import org.apache.flink.runtime.state.VoidNamespace;
import org.apache.flink.runtime.state.VoidNamespaceSerializer;
import org.apache.flink.util.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

import static org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.BACKEND;
import static org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.REUSE_MODE;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateStore.BackendType.FLUSS;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateStore.BackendType.KAFKA;

/**
 * Owns the durable-execution side of {@link ActionExecutionOperator}: the optional {@link
 * ActionStateStore}, the recovery-marker operator state, the per-checkpoint sequence-number map,
 * and the per-{@link ActionTask} {@link RunnerContextImpl.DurableExecutionContext} map.
 *
 * <p>Durable mode is optional. If no {@link ActionStateStore} is configured (and none is
 * pre-injected via the constructor), all {@code maybe*} methods are no-ops and {@link
 * #hasDurableStore()} returns {@code false}. This lets the operator stay agnostic of whether
 * durable execution is enabled.
 *
 * <p>Lifecycle: instantiated in the operator constructor. {@link
 * #maybeInitActionStateStore(AgentConfiguration, int, TypeSerializer)} runs from BOTH the
 * operator's {@code initializeState()} and {@code open()} — recovery requires the store to be
 * configured before {@link #handleRecovery(OperatorStateBackend, IntPredicate)} reads from it, and
 * the {@code open()} call ensures the store is also available on the normal (non-recovery) path.
 * The method creates a default Kafka-backed store when one was not pre-injected, and is idempotent
 * on the second call. {@link #handleRecovery(OperatorStateBackend, IntPredicate)} runs from the
 * operator's {@code initializeState()} during recovery. {@link
 * #initRecoveryMarkerState(OperatorStateBackend)} runs from the operator's {@code open()}. {@link
 * #close()} closes the underlying store.
 *
 * <p>The manager owns the durable contexts that follow actions across suspensions.
 */
class DurableExecutionManager implements ActionStatePersister, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DurableExecutionManager.class);

    private static final String LAST_COMPLETED_SEQUENCE_NUMBER_STATE_NAME =
            "lastCompletedSequenceNumber";

    private ActionStateStore actionStateStore;
    private ActionStateReuseMode reuseMode = REUSE_MODE.getDefaultValue();
    private transient ListState<Object> recoveryMarkerOpState;
    private transient ValueState<Long> lastCompletedSequenceNumberKState;
    private final Map<Long, Map<Object, Long>> checkpointIdToSeqNums;

    private final Map<ActionTask, RunnerContextImpl.DurableExecutionContext>
            actionTaskDurableContexts;

    /**
     * @param actionStateStore an optional pre-injected store, primarily for tests. When {@code
     *     null}, {@link #maybeInitActionStateStore(AgentConfiguration, int, TypeSerializer)} may
     *     create a default store based on configuration; otherwise durable execution is disabled.
     */
    DurableExecutionManager(@Nullable ActionStateStore actionStateStore) {
        this.actionStateStore = actionStateStore;
        this.checkpointIdToSeqNums = new HashMap<>();
        this.actionTaskDurableContexts = new HashMap<>();
    }

    /**
     * Lazily creates a default {@link ActionStateStore} from configuration if none was
     * pre-injected.
     *
     * <p>Without a pre-injected store, an unset backend disables durable execution and an unknown
     * backend fails initialization. The reuse mode is read only when a store is in use.
     *
     * @param config the agent configuration carrying the backend selection and reuse mode.
     * @param maxParallelism the operator maximum parallelism used for key-group assignment.
     * @param keySerializer the operator serializer that defines durable business-key identity.
     */
    void maybeInitActionStateStore(
            AgentConfiguration config, int maxParallelism, TypeSerializer<?> keySerializer) {
        if (actionStateStore == null) {
            String backend = config.get(BACKEND);
            if (KAFKA.getType().equalsIgnoreCase(backend)) {
                LOG.info("Using Kafka as backend of action state store.");
                actionStateStore =
                        new KafkaActionStateStore(
                                config, new ActionStateKeyEncoder(maxParallelism, keySerializer));
            } else if (FLUSS.getType().equalsIgnoreCase(backend)) {
                LOG.info("Using Fluss as backend of action state store.");
                actionStateStore =
                        new FlussActionStateStore(
                                config, new ActionStateKeyEncoder(maxParallelism, keySerializer));
            } else if (backend != null) {
                throw new IllegalArgumentException(
                        BACKEND.getKey() + ": expected kafka or fluss, got " + backend);
            }
        }
        if (actionStateStore != null) {
            reuseMode = config.get(REUSE_MODE);
        }
    }

    boolean hasDurableStore() {
        return actionStateStore != null;
    }

    void initRecoveryMarkerState(OperatorStateBackend operatorStateBackend) throws Exception {
        if (actionStateStore != null) {
            recoveryMarkerOpState =
                    operatorStateBackend.getUnionListState(RecoveryMarkerState.descriptor());
        }
    }

    /**
     * Registers the per-key {@code lastCompletedSequenceNumber} value state.
     *
     * <p>This state tracks, per key, the latest message sequence number whose action chain finished
     * processing. It is used by {@link #snapshotState} so that {@link #notifyCheckpointComplete}
     * can prune durable action state strictly up to the sequence number that was committed by the
     * corresponding checkpoint. Called from the operator's {@code open()} after keyed state is
     * available. No-op when durable execution is disabled.
     *
     * @param runtimeContext the operator's runtime context, used to obtain the value state handle.
     */
    void initializeKeyedStates(RuntimeContext runtimeContext) throws Exception {
        if (actionStateStore != null) {
            lastCompletedSequenceNumberKState =
                    runtimeContext.getState(
                            new ValueStateDescriptor<>(
                                    LAST_COMPLETED_SEQUENCE_NUMBER_STATE_NAME, Long.class));
        }
    }

    /**
     * Records the sequence number of the most recently completed input event for the current key.
     *
     * <p>Must be called under a keyed context after all action tasks generated by an input event
     * have finished. The recorded value is later picked up by {@link #snapshotState} during
     * checkpoint snapshotting. No-op when durable execution is disabled.
     *
     * @param sequenceNum the per-key sequence number that just finished processing.
     */
    void updateLastCompletedSequenceNumber(long sequenceNum) throws Exception {
        if (actionStateStore != null) {
            lastCompletedSequenceNumberKState.update(sequenceNum);
        }
    }

    /**
     * Replays recovery markers from the operator's union-list state to rebuild durable action
     * state.
     *
     * <p>Called from the operator's {@code initializeState()}, which runs before {@code open()}.
     * This means {@link #recoveryMarkerOpState} is not yet initialized, so the union-list state
     * descriptor is re-created here using the same descriptor name — Flink returns the same
     * underlying state. No-op when durable execution is disabled.
     *
     * <p>UnionListState broadcasts every subtask's recovery marker to all subtasks, so a naive
     * replay would load the full key set into every subtask's cache, where the foreign keys are
     * never pruned and stay resident for the whole attempt (the orphan-state leak). {@code
     * ownershipFilter} restricts the rebuilt cache to key-groups owned by the current subtask; it
     * is installed on the store just before {@link #rebuildState(List)}.
     *
     * <p>When the store reports that its records can't be reused, {@link
     * ActionStateReuseMode#STRICT} fails the restore and {@link ActionStateReuseMode#BEST_EFFORT}
     * logs a warning and continues without the stored records, so the affected Actions run again.
     * Any other store failure propagates in both modes.
     *
     * @param operatorStateBackend the operator state backend used to obtain the recovery-marker
     *     union-list state.
     * @param ownershipFilter predicate accepting only the key-groups owned by the current subtask;
     *     {@code null} retains all keys (e.g. for the in-memory/test backends).
     */
    void handleRecovery(
            OperatorStateBackend operatorStateBackend, @Nullable IntPredicate ownershipFilter)
            throws Exception {
        if (actionStateStore != null) {
            List<Object> markers = new ArrayList<>();
            ListState<Object> markerState =
                    operatorStateBackend.getUnionListState(RecoveryMarkerState.descriptor());
            Iterable<Object> recoveryMarkers = markerState.get();
            if (recoveryMarkers != null) {
                recoveryMarkers.forEach(markers::add);
            }
            LOG.info("Rebuilding action state from {} recovery markers", markers.size());
            actionStateStore.setOwnershipFilter(ownershipFilter);
            try {
                actionStateStore.rebuildState(markers);
            } catch (ActionStateReuseException e) {
                if (reuseMode != ActionStateReuseMode.BEST_EFFORT) {
                    throw new ActionStateReuseException(
                            String.format(
                                    "Restore failed because the stored Action state can't be reused and %s is %s. "
                                            + "If the records still exist, for example the configured topic or table is wrong or this build can't read them, fix the configuration or roll back the build and restore again. "
                                            + "Otherwise restore the same checkpoint or savepoint once with %s set to %s; "
                                            + "Actions whose records are lost run again and may repeat their side effects.",
                                    REUSE_MODE.getKey(),
                                    reuseMode,
                                    REUSE_MODE.getKey(),
                                    ActionStateReuseMode.BEST_EFFORT),
                            e);
                }
                LOG.warn(
                        "The stored Action state can't be reused. Because {} is {}, the stored records are ignored and the affected Actions run again, which may repeat their side effects.",
                        REUSE_MODE.getKey(),
                        reuseMode,
                        e);
            }
        }
    }

    @Nullable
    ActionState maybeGetActionState(Object key, long sequenceNum, Action action, Event event)
            throws Exception {
        return actionStateStore == null
                ? null
                : actionStateStore.get(key, sequenceNum, action, event);
    }

    void maybeInitActionState(Object key, long sequenceNum, Action action, Event event)
            throws Exception {
        if (actionStateStore != null) {
            if (actionStateStore.get(key, sequenceNum, action, event) == null) {
                actionStateStore.put(key, sequenceNum, action, event, new ActionState(event));
            }
        }
    }

    /**
     * Persists the result of a finished {@link ActionTask} to the durable store.
     *
     * <p>No-op when no store is configured or when the task did not finish (e.g. it suspended on a
     * continuation). On finish, accumulates the task's memory updates and emitted output events
     * into the {@link ActionState}, marks it completed, persists it, and clears the in-context
     * durable bookkeeping.
     *
     * @param key the key under which the action ran.
     * @param sequenceNum the per-key message sequence number.
     * @param action the action being persisted.
     * @param event the input event that triggered this action.
     * @param context the runner context whose memory updates will be folded into the action state.
     * @param actionTaskResult the result of running the action task.
     */
    void maybePersistTaskResult(
            Object key,
            long sequenceNum,
            Action action,
            Event event,
            RunnerContextImpl context,
            ActionTask.ActionTaskResult actionTaskResult)
            throws Exception {
        if (actionStateStore == null) {
            return;
        }

        if (!actionTaskResult.isFinished()) {
            return;
        }

        ActionState actionState = actionStateStore.get(key, sequenceNum, action, event);

        for (MemoryUpdate memoryUpdate : context.getSensoryMemoryUpdates()) {
            actionState.addSensoryMemoryUpdate(memoryUpdate);
        }

        for (MemoryUpdate memoryUpdate : context.getShortTermMemoryUpdates()) {
            actionState.addShortTermMemoryUpdate(memoryUpdate);
        }

        for (Event outputEvent : actionTaskResult.getOutputEvents()) {
            actionState.addEvent(outputEvent);
        }
        actionState.markCompleted();
        actionState.getTimerOperations().addAll(context.getTimerOperations());

        actionStateStore.put(key, sequenceNum, action, event, actionState);

        context.clearDurableExecutionContext();
    }

    /**
     * Wires a {@link RunnerContextImpl.DurableExecutionContext} onto the given action task's runner
     * context.
     *
     * <p>Returns immediately when no durable store is configured. Otherwise reuses an existing
     * {@link RunnerContextImpl.DurableExecutionContext} held in the per-task map (i.e. when
     * resuming a continuation), or creates a fresh one bound to this manager so that nested
     * persists route back through {@link #persist}.
     *
     * @param actionTask the action task to attach the context to.
     * @param actionState the action state for this (key, sequenceNum, action, event).
     * @param seqNum the per-key sequence number.
     */
    void setupDurableExecutionContext(ActionTask actionTask, ActionState actionState, long seqNum) {
        if (actionStateStore == null) {
            return;
        }

        RunnerContextImpl.DurableExecutionContext durableContext;
        if (actionTaskDurableContexts.containsKey(actionTask)) {
            durableContext = actionTaskDurableContexts.get(actionTask);
        } else {
            durableContext =
                    new RunnerContextImpl.DurableExecutionContext(
                            actionTask.getKey(),
                            seqNum,
                            actionTask.action,
                            actionTask.event,
                            actionState,
                            this);
            putDurableContext(actionTask, durableContext);
        }

        actionTask.getRunnerContext().setDurableExecutionContext(durableContext);
    }

    @Override
    public void persist(
            Object key, long sequenceNumber, Action action, Event event, ActionState actionState) {
        try {
            actionStateStore.put(key, sequenceNumber, action, event, actionState);
        } catch (Exception e) {
            LOG.error("Failed to persist ActionState", e);
            if (CancellationUtils.isCancellation(e)) {
                ExceptionUtils.rethrow(e);
            }
            throw UncapturableException.wrap(e);
        }
    }

    /**
     * Prunes durable state for all per-key sequence numbers that were captured at the time of the
     * given checkpoint.
     *
     * <p>The mapping from checkpoint id to per-key sequence numbers must have been recorded earlier
     * via {@link #snapshotState}. After pruning, the entry for that checkpoint is removed. No-op
     * when durable execution is disabled.
     *
     * <p><b>Invariant:</b> the {@code checkpointIdToSeqNums.remove} below, the {@code put} in
     * {@link #snapshotState}, and the {@code remove} in {@link #notifyCheckpointAborted} MUST all
     * share the same {@code actionStateStore != null} guard. Every snapshotted entry is released by
     * exactly one of the two paths — Flink notifies either {@code notifyCheckpointComplete} OR
     * {@code notifyCheckpointAborted} for each checkpoint, never both. Dropping the guard on any
     * side breaks the symmetry and reintroduces the unbounded-map leak tracked by <a
     * href="https://github.com/apache/flink-agents/issues/645">issue #645</a> (complete path) or <a
     * href="https://github.com/apache/flink-agents/issues/665">issue #665</a> (abort path).
     *
     * @param checkpointId the id of the completed checkpoint.
     */
    void notifyCheckpointComplete(long checkpointId) {
        if (actionStateStore != null) {
            Map<Object, Long> keyToSeqNum =
                    checkpointIdToSeqNums.getOrDefault(checkpointId, new HashMap<>());
            for (Map.Entry<Object, Long> entry : keyToSeqNum.entrySet()) {
                actionStateStore.pruneState(entry.getKey(), entry.getValue());
            }
            checkpointIdToSeqNums.remove(checkpointId);
        }
    }

    /**
     * Releases the per-checkpoint sequence-number snapshot recorded by {@link #snapshotState} when
     * Flink aborts the checkpoint instead of completing it. Unlike {@link
     * #notifyCheckpointComplete}, this method does NOT prune durable action state: the aborted
     * checkpoint's writes were never committed, so the previously-pruned-up-to point is still the
     * {@code lastCompletedSequenceNumber} from the last successful checkpoint, and any state
     * recorded since is still load-bearing for recovery from that prior checkpoint. We only release
     * the in-memory tracking entry to prevent unbounded growth of {@code checkpointIdToSeqNums}
     * when checkpoints abort under sustained pressure (issue #665).
     *
     * <p>Safe when no entry exists for {@code checkpointId} (e.g., abort fires for a checkpoint
     * this task never snapshotted): {@link Map#remove} returns {@code null}. No-op when durable
     * execution is disabled.
     *
     * <p><b>Invariant:</b> see {@link #snapshotState} — together with {@link
     * #notifyCheckpointComplete}, this method shares the same {@code actionStateStore != null}
     * guard that releases entries recorded by the snapshot side. Dropping the guard on any side
     * breaks the symmetry and reintroduces the unbounded-map leak tracked by <a
     * href="https://github.com/apache/flink-agents/issues/645">issue #645</a> (complete path) or <a
     * href="https://github.com/apache/flink-agents/issues/665">issue #665</a> (abort path).
     *
     * @param checkpointId the id of the aborted checkpoint.
     */
    void notifyCheckpointAborted(long checkpointId) {
        if (actionStateStore != null) {
            checkpointIdToSeqNums.remove(checkpointId);
        }
    }

    /**
     * Captures the per-key {@code lastCompletedSequenceNumber} across all keys and associates the
     * snapshot with the given checkpoint id after the recovery marker has been saved.
     *
     * <p>Called from the operator's {@code snapshotState}. Keys whose state has no recorded value
     * are skipped (this happens for keys that produced no completed action chain yet). The recorded
     * boundaries are passed to the store before capturing the recovery marker. Only after that
     * succeeds is the mapping registered for pruning, so failed snapshots leave no tracking entry.
     * The mapping is consulted later by {@link #notifyCheckpointComplete(long)} to prune durable
     * state strictly up to the sequence number that was committed by that checkpoint. No-op when
     * durable execution is disabled.
     *
     * <p><b>Invariant:</b> the {@code checkpointIdToSeqNums.put} below, the {@code remove} in
     * {@link #notifyCheckpointComplete(long)}, and the {@code remove} in {@link
     * #notifyCheckpointAborted(long)} MUST all share the same {@code actionStateStore != null}
     * guard. Dropping the guard on any side breaks the symmetry and reintroduces the unbounded-map
     * leak tracked by <a href="https://github.com/apache/flink-agents/issues/645">issue #645</a>
     * (complete path) or <a href="https://github.com/apache/flink-agents/issues/665">issue #665</a>
     * (abort path).
     *
     * @param keyedStateBackend the keyed state backend to scan.
     * @param checkpointId the id of the checkpoint being snapshotted.
     */
    @SuppressWarnings("unchecked")
    void snapshotState(KeyedStateBackend<?> keyedStateBackend, long checkpointId) throws Exception {
        if (actionStateStore == null) {
            return;
        }
        HashMap<Object, Long> keyToSeqNum = new HashMap<>();
        ((KeyedStateBackend<Object>) keyedStateBackend)
                .applyToAllKeys(
                        VoidNamespace.INSTANCE,
                        VoidNamespaceSerializer.INSTANCE,
                        new ValueStateDescriptor<>(
                                LAST_COMPLETED_SEQUENCE_NUMBER_STATE_NAME, Long.class),
                        (key, state) -> {
                            Long completedSequenceNumber = state.value();
                            if (completedSequenceNumber != null) {
                                keyToSeqNum.put(key, completedSequenceNumber);
                            }
                        });
        Object recoveryMarker = actionStateStore.getRecoveryMarker(keyToSeqNum);
        if (recoveryMarker != null) {
            recoveryMarkerOpState.update(List.of(recoveryMarker));
        }
        checkpointIdToSeqNums.put(checkpointId, keyToSeqNum);
    }

    // --- Durable execution context map accessors ---

    @Nullable
    RunnerContextImpl.DurableExecutionContext getDurableContext(ActionTask actionTask) {
        return actionTaskDurableContexts.get(actionTask);
    }

    void putDurableContext(
            ActionTask actionTask, RunnerContextImpl.DurableExecutionContext context) {
        actionTaskDurableContexts.put(actionTask, context);
    }

    void removeDurableContext(ActionTask actionTask) {
        actionTaskDurableContexts.remove(actionTask);
    }

    boolean hasDurableContext(ActionTask actionTask) {
        return actionTaskDurableContexts.containsKey(actionTask);
    }

    @VisibleForTesting
    @Nullable
    ActionStateStore getActionStateStore() {
        return actionStateStore;
    }

    @VisibleForTesting
    Map<Long, Map<Object, Long>> getCheckpointIdToSeqNums() {
        return checkpointIdToSeqNums;
    }

    @Override
    public void close() throws Exception {
        if (actionStateStore != null) {
            actionStateStore.close();
        }
    }
}
