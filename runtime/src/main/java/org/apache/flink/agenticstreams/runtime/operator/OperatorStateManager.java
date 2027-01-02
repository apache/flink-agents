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
import org.apache.flink.agenticstreams.api.configuration.DurationUtils;
import org.apache.flink.agenticstreams.api.context.MemoryUpdate;
import org.apache.flink.agenticstreams.api.context.TimerMode;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions.TtlUpdate;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions.TtlVisibility;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl.MemoryContext;
import org.apache.flink.agenticstreams.runtime.memory.KeyedMemory;
import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl;
import org.apache.flink.agenticstreams.runtime.timer.TimerOperation;
import org.apache.flink.agenticstreams.runtime.timer.TimerOperationSerializer;
import org.apache.flink.agenticstreams.runtime.tracelog.AgentRunTrace;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ListStateDescriptor;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.state.MapStateDescriptor;
import org.apache.flink.api.common.state.StateTtlConfig;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.api.common.state.ValueStateDescriptor;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.api.common.typeutils.base.StringSerializer;
import org.apache.flink.runtime.state.KeyGroupRange;
import org.apache.flink.runtime.state.KeyGroupRangeAssignment;
import org.apache.flink.runtime.state.KeyedStateBackend;
import org.apache.flink.runtime.state.KeyedStateFunction;
import org.apache.flink.runtime.state.OperatorStateBackend;
import org.apache.flink.runtime.state.VoidNamespace;
import org.apache.flink.runtime.state.VoidNamespaceSerializer;
import org.apache.flink.util.function.ThrowingRunnable;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.runtime.utils.StateUtil.*;
import static org.apache.flink.util.Preconditions.checkState;

/**
 * Owns all Flink state used by {@link ActionExecutionOperator} and exposes a narrow API for
 * accessing it.
 *
 * <p>Owned state:
 *
 * <ul>
 *   <li>Keyed list state of pending {@link ActionTask}s for the current key.
 *   <li>Keyed map state of pulled root tasks awaiting commit on the worker engine.
 *   <li>Keyed list state of pending {@link Event}s buffered while another input is processing.
 *   <li>Keyed value state holding the per-key message sequence number.
 *   <li>Keyed map states for sensory and short-term memory.
 *   <li>Keyed value state holding the active {@link AgentRunTrace}.
 *   <li>Keyed map state of timer registrations and their Event payloads.
 *   <li>Operator union-list state of keys currently being processed (used after rescale to recover
 *       in-flight work).
 * </ul>
 *
 * <p>Lifecycle: instantiated by the operator's {@code initializeState()} (the Flink lifecycle runs
 * {@code initializeState} before {@code open}). Both {@link
 * #initializeKeyedStates(org.apache.flink.api.common.functions.RuntimeContext, AgentPlan)} and
 * {@link #initializeOperatorStates(OperatorStateBackend, TypeSerializer)} are invoked later from
 * the operator's {@code open()}. There is no explicit close — the underlying state handles are
 * owned by Flink.
 *
 * <p>Design constraint: package-private; no manager-to-manager held references. Cross-cutting data
 * flows via method parameters.
 */
class OperatorStateManager {
    static final String MESSAGE_SEQUENCE_NUMBER_STATE_NAME = "messageSequenceNumber";
    static final String ACTION_TASK_STATE_NAME = "actionTasks";
    static final String IN_FLIGHT_ACTION_TASK_STATE_NAME = "inFlightActionTasks";
    static final String PENDING_INPUT_EVENT_STATE_NAME = "pendingInputEvents";
    static final String AGENT_RUN_TRACE_STATE_NAME = "agentRunTrace";
    private static final String TIMER_REGISTRATIONS_STATE_NAME = "timerRegistrations";

    static final String PROCESSING_KEYS_STATE_NAME = "currentProcessingKeys";

    private ListState<ActionTask> actionTasksKState;
    private MapState<Long, ActionTask> inFlightActionTasksKState;
    private ListState<Event> pendingInputEventsKState;
    private ValueState<AgentRunTrace> agentRunTraceKState;
    private ListState<Object> currentProcessingKeysOpState;
    private ValueState<Long> sequenceNumberKState;
    private MapState<String, MemoryObjectImpl.MemoryItem> sensoryMemState;
    private MapState<String, MemoryObjectImpl.MemoryItem> shortTermMemState;
    private KeyedMemory sensoryMemory;
    private KeyedMemory shortTermMemory;
    private MapState<String, TimerOperation> timerRegistrations;

    OperatorStateManager() {}

    /**
     * Registers all keyed-state descriptors against the operator's runtime context.
     *
     * <p>Registers: sensory memory map state, short-term memory map state, the per-key message
     * sequence-number value state, the per-key list of pending {@link ActionTask}s, the per-key
     * list of buffered {@link Event}s, and the timer-registration map state. Called from the
     * operator's {@code open()} method.
     *
     * @param runtimeContext the operator's runtime context, used to obtain keyed state handles.
     */
    void initializeKeyedStates(
            org.apache.flink.api.common.functions.RuntimeContext runtimeContext,
            AgentConfiguration agentConfiguration)
            throws Exception {
        // init sensoryMemState
        MapStateDescriptor<String, MemoryObjectImpl.MemoryItem> sensoryMemStateDescriptor =
                new MapStateDescriptor<>(
                        "sensoryMemory",
                        TypeInformation.of(String.class),
                        TypeInformation.of(MemoryObjectImpl.MemoryItem.class));
        sensoryMemState = runtimeContext.getMapState(sensoryMemStateDescriptor);
        sensoryMemory = new KeyedMemory(sensoryMemState);

        // init shortTermMemState
        MapStateDescriptor<String, MemoryObjectImpl.MemoryItem> shortTermMemStateDescriptor =
                new MapStateDescriptor<>(
                        "shortTermMemory",
                        TypeInformation.of(String.class),
                        TypeInformation.of(MemoryObjectImpl.MemoryItem.class));
        maybeEnableShortTermMemoryTTL(shortTermMemStateDescriptor, agentConfiguration);
        shortTermMemState = runtimeContext.getMapState(shortTermMemStateDescriptor);
        shortTermMemory =
                new KeyedMemory(shortTermMemState, shortTermMemStateDescriptor.getTtlConfig());

        // init sequence number state for per key message ordering
        sequenceNumberKState =
                runtimeContext.getState(
                        new ValueStateDescriptor<>(MESSAGE_SEQUENCE_NUMBER_STATE_NAME, Long.class));

        // init agent processing related state
        actionTasksKState =
                runtimeContext.getListState(
                        new ListStateDescriptor<>(
                                ACTION_TASK_STATE_NAME, TypeInformation.of(ActionTask.class)));
        inFlightActionTasksKState = runtimeContext.getMapState(inFlightActionTasksDescriptor());
        pendingInputEventsKState =
                runtimeContext.getListState(
                        new ListStateDescriptor<>(
                                PENDING_INPUT_EVENT_STATE_NAME, TypeInformation.of(Event.class)));
        agentRunTraceKState =
                runtimeContext.getState(
                        new ValueStateDescriptor<>(
                                AGENT_RUN_TRACE_STATE_NAME, AgentRunTrace.class));

        // init timer registrations
        timerRegistrations = runtimeContext.getMapState(timerRegistrationsDescriptor());
    }

    /**
     * Attaches Flink {@link StateTtlConfig} when {@link
     * ShortTermMemoryOptions#SHORT_TERM_MEMORY_STATE_TTL} is positive. The duration is truncated
     * with {@link Duration#toMillis()}, which is the precision Flink state TTL stores. Unset, null,
     * zero, and negative values disable TTL. A positive duration that converts to {@code 0} ms is
     * rejected at job submission before this operator is constructed.
     */
    private void maybeEnableShortTermMemoryTTL(
            MapStateDescriptor<String, MemoryObjectImpl.MemoryItem> descriptor,
            AgentConfiguration agentConfiguration) {
        Duration ttl = agentConfiguration.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL);
        if (!DurationUtils.isPositive(ttl)) {
            return;
        }
        Duration truncated = Duration.ofMillis(ttl.toMillis());

        TtlUpdate updateType =
                agentConfiguration.get(
                        ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL_UPDATE_TYPE);

        TtlVisibility stateVisibility =
                agentConfiguration.get(
                        ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL_VISIBILITY);

        StateTtlConfig ttlConfig =
                StateTtlConfig.newBuilder(truncated)
                        .setUpdateType(toFlinkUpdateType(updateType))
                        .setStateVisibility(toFlinkStateVisibility(stateVisibility))
                        .cleanupFullSnapshot()
                        .build();
        descriptor.enableTimeToLive(ttlConfig);
    }

    private StateTtlConfig.UpdateType toFlinkUpdateType(TtlUpdate updateType) {
        switch (updateType) {
            case ON_CREATE_AND_WRITE:
                return StateTtlConfig.UpdateType.OnCreateAndWrite;
            case ON_READ_AND_WRITE:
                return StateTtlConfig.UpdateType.OnReadAndWrite;
            default:
                throw new IllegalArgumentException("Unsupported TTL update type: " + updateType);
        }
    }

    private StateTtlConfig.StateVisibility toFlinkStateVisibility(TtlVisibility stateVisibility) {
        switch (stateVisibility) {
            case NEVER_RETURN_EXPIRED:
                return StateTtlConfig.StateVisibility.NeverReturnExpired;
            case RETURN_EXPIRED_IF_NOT_CLEANED_UP:
                return StateTtlConfig.StateVisibility.ReturnExpiredIfNotCleanedUp;
            default:
                throw new IllegalArgumentException(
                        "Unsupported TTL state visibility: " + stateVisibility);
        }
    }

    /**
     * Registers operator-level (non-keyed) state.
     *
     * <p>A union-list lets every subtask see all keys after a rescale. The operator filters
     * restored keys by key-group ownership before resuming work.
     */
    void initializeOperatorStates(
            OperatorStateBackend operatorStateBackend, TypeSerializer<?> inputKeySerializer)
            throws Exception {
        // Every value in this list is a key from the operator's keyed backend.
        @SuppressWarnings("unchecked")
        TypeSerializer<Object> keySerializer = (TypeSerializer<Object>) inputKeySerializer;
        currentProcessingKeysOpState =
                operatorStateBackend.getUnionListState(
                        new ListStateDescriptor<>(
                                PROCESSING_KEYS_STATE_NAME, keySerializer.duplicate()));
    }

    /**
     * Advances the per-key message sequence number.
     *
     * <p>If the state has no value for the current key, sets it to {@code 0L}. Otherwise increments
     * the existing value by one. Must be called under a keyed context.
     */
    void initOrIncSequenceNumber() throws Exception {
        // Initialize the sequence number state if it does not exist.
        Long sequenceNumber = sequenceNumberKState.value();
        if (sequenceNumber == null) {
            sequenceNumberKState.update(0L);
        } else {
            sequenceNumberKState.update(sequenceNumber + 1);
        }
    }

    long getSequenceNumber() throws Exception {
        return sequenceNumberKState.value();
    }

    boolean hasMoreActionTasks() throws Exception {
        return listStateNotEmpty(actionTasksKState);
    }

    /**
     * Counts the pending {@link ActionTask}s buffered for the current key without removing any.
     * Used on recovery to grant one pull credit per already-queued task.
     */
    int countActionTasks() throws Exception {
        int count = 0;
        for (ActionTask ignored : actionTasksKState.get()) {
            count++;
        }
        return count;
    }

    /**
     * Removes and returns the next pending {@link ActionTask} for the current key.
     *
     * @return the next {@link ActionTask}, or {@code null} if the queue for the current key is
     *     empty.
     */
    @Nullable
    ActionTask pollNextActionTask() throws Exception {
        return pollFromListState(actionTasksKState);
    }

    void addActionTask(ActionTask actionTask) throws Exception {
        actionTasksKState.add(actionTask);
    }

    /** Records a pulled root task until its mailbox commit finishes, under the execution lock. */
    void addInFlightActionTask(long taskIndex, ActionTask actionTask) throws Exception {
        inFlightActionTasksKState.put(taskIndex, actionTask);
    }

    void removeInFlightActionTask(long taskIndex) throws Exception {
        inFlightActionTasksKState.remove(taskIndex);
    }

    private static MapStateDescriptor<Long, ActionTask> inFlightActionTasksDescriptor() {
        return new MapStateDescriptor<>(
                IN_FLIGHT_ACTION_TASK_STATE_NAME,
                TypeInformation.of(Long.class),
                TypeInformation.of(ActionTask.class));
    }

    /**
     * Restores pulled roots ahead of the unstarted FIFO before either engine starts dispatching.
     * Workers and continuations are transient; roots replay their child graphs on recovery. The
     * map's iteration order is unspecified, so retain the original per-key dispatch order
     * explicitly.
     */
    void restoreInFlightActionTasks(KeyedStateBackend<?> keyedStateBackend) throws Exception {
        keyedStateBackend.applyToAllKeys(
                VoidNamespace.INSTANCE,
                VoidNamespaceSerializer.INSTANCE,
                inFlightActionTasksDescriptor(),
                (key, state) -> {
                    List<Map.Entry<Long, ActionTask>> entries = new ArrayList<>();
                    state.entries().forEach(entries::add);
                    entries.sort(Map.Entry.comparingByKey());
                    List<ActionTask> tasks = new ArrayList<>();
                    for (Map.Entry<Long, ActionTask> entry : entries) {
                        tasks.add(entry.getValue());
                    }
                    actionTasksKState.get().forEach(tasks::add);
                    actionTasksKState.update(tasks);
                    state.clear();
                });
    }

    @VisibleForTesting
    @Nullable
    AgentRunTrace getAgentRunTrace() throws Exception {
        return agentRunTraceKState.value();
    }

    void setAgentRunTrace(AgentRunTrace trace) throws Exception {
        agentRunTraceKState.update(trace);
    }

    void clearAgentRunTrace() throws Exception {
        agentRunTraceKState.clear();
    }

    AgentRunTrace restoreAgentRunTrace() throws Exception {
        AgentRunTrace trace = agentRunTraceKState.value();
        checkState(trace != null, "Missing trace state for the active Agent Run");
        return trace;
    }

    void addPendingInputEvent(Event event) throws Exception {
        pendingInputEventsKState.add(event);
    }

    /**
     * Removes and returns the next pending input {@link Event} buffered for the current key.
     *
     * @return the next buffered input {@link Event}, or {@code null} if the buffer for the current
     *     key is empty.
     */
    @Nullable
    Event pollNextPendingInputEvent() throws Exception {
        return pollFromListState(pendingInputEventsKState);
    }

    void addProcessingKey(Object key) throws Exception {
        currentProcessingKeysOpState.add(key);
    }

    void replaceProcessingKeys(List<Object> keys) throws Exception {
        currentProcessingKeysOpState.update(keys);
    }

    int removeProcessingKey(Object key) throws Exception {
        return removeFromListState(currentProcessingKeysOpState, key);
    }

    boolean hasProcessingKeys() throws Exception {
        return listStateNotEmpty(currentProcessingKeysOpState);
    }

    Iterable<Object> getProcessingKeys() throws Exception {
        return currentProcessingKeysOpState.get();
    }

    /** Creates private Sensory and Short-Term Memory views for an Action using keyed state. */
    MemoryContext createMemoryContext() {
        return new MemoryContext(sensoryMemory.newView(), shortTermMemory.newView());
    }

    MapState<String, MemoryObjectImpl.MemoryItem> getSensoryMemState() {
        return sensoryMemState;
    }

    MapState<String, MemoryObjectImpl.MemoryItem> getShortTermMemState() {
        return shortTermMemState;
    }

    /**
     * Validates an Action's Sensory and Short-Term Memory updates before publishing either. A
     * conflict in either memory discards all pending updates from the Action. Backend failures
     * during publication follow Flink's recovery rules.
     *
     * @return the prepared writes to run in the same mailbox turn after output dispatch
     */
    ThrowingRunnable<Exception> prepareMemoryCommit(
            List<MemoryUpdate> sensoryUpdates, List<MemoryUpdate> shortTermUpdates)
            throws Exception {
        if (sensoryUpdates.isEmpty() && shortTermUpdates.isEmpty()) {
            return () -> {};
        }
        var sensory = sensoryMemory.prepare(sensoryUpdates);
        var shortTerm = shortTermMemory.prepare(shortTermUpdates);
        return () -> {
            sensory.run();
            shortTerm.run();
        };
    }

    MapState<String, TimerOperation> getTimerRegistrations() {
        return timerRegistrations;
    }

    boolean hasCurrentRunTimers() throws Exception {
        for (TimerOperation registration : timerRegistrations.values()) {
            if (registration.getMode() == TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER) {
                return true;
            }
        }
        return false;
    }

    KeyGroupRange getCurrentSubtaskKeyGroupRange(
            int maxParallelism,
            org.apache.flink.api.common.functions.RuntimeContext runtimeContext) {
        int parallelism = runtimeContext.getTaskInfo().getNumberOfParallelSubtasks();
        int subtaskIndex = runtimeContext.getTaskInfo().getIndexOfThisSubtask();
        return KeyGroupRangeAssignment.computeKeyGroupRangeForOperatorIndex(
                maxParallelism, parallelism, subtaskIndex);
    }

    boolean isKeyOwnedByCurrentSubtask(
            Object key, int maxParallelism, KeyGroupRange currentSubtaskKeyGroupRange) {
        int keyGroup = KeyGroupRangeAssignment.assignToKeyGroup(key, maxParallelism);
        return currentSubtaskKeyGroupRange.contains(keyGroup);
    }

    /**
     * Applies a function to the pending-input-event list state for every key in the backend.
     *
     * <p>Used during recovery to scan all keys that hold buffered input events so the operator can
     * resume processing them after a restore.
     *
     * @param keyedStateBackend the keyed state backend to scan.
     * @param function the function to apply per (key, list-state) pair.
     */
    @SuppressWarnings("unchecked")
    void forEachPendingInputEventKey(
            KeyedStateBackend<?> keyedStateBackend,
            KeyedStateFunction<Object, ListState<Event>> function)
            throws Exception {
        ((KeyedStateBackend<Object>) keyedStateBackend)
                .applyToAllKeys(
                        VoidNamespace.INSTANCE,
                        VoidNamespaceSerializer.INSTANCE,
                        new ListStateDescriptor<>(
                                PENDING_INPUT_EVENT_STATE_NAME, TypeInformation.of(Event.class)),
                        function);
    }

    /** Applies a function to the pending-action-task list state for every key in the backend. */
    @SuppressWarnings("unchecked")
    void forEachActionTaskKey(
            KeyedStateBackend<?> keyedStateBackend,
            KeyedStateFunction<Object, ListState<ActionTask>> function)
            throws Exception {
        ((KeyedStateBackend<Object>) keyedStateBackend)
                .applyToAllKeys(
                        VoidNamespace.INSTANCE,
                        VoidNamespaceSerializer.INSTANCE,
                        new ListStateDescriptor<>(
                                ACTION_TASK_STATE_NAME, TypeInformation.of(ActionTask.class)),
                        function);
    }

    /** Applies a function to the timer-registration map state for every key in the backend. */
    @SuppressWarnings("unchecked")
    void forEachTimerKey(
            KeyedStateBackend<?> keyedStateBackend,
            KeyedStateFunction<Object, MapState<String, TimerOperation>> function)
            throws Exception {
        ((KeyedStateBackend<Object>) keyedStateBackend)
                .applyToAllKeys(
                        VoidNamespace.INSTANCE,
                        VoidNamespaceSerializer.INSTANCE,
                        timerRegistrationsDescriptor(),
                        function);
    }

    private static MapStateDescriptor<String, TimerOperation> timerRegistrationsDescriptor() {
        return new MapStateDescriptor<>(
                TIMER_REGISTRATIONS_STATE_NAME,
                StringSerializer.INSTANCE,
                TimerOperationSerializer.INSTANCE);
    }
}
