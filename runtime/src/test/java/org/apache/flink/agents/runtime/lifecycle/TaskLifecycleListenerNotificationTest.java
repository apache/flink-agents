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

package org.apache.flink.agents.runtime.lifecycle;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.EventType;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.ActionStateStore;
import org.apache.flink.agents.runtime.actionstate.InMemoryActionStateStore;
import org.apache.flink.agents.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperator;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperatorFactory;
import org.apache.flink.agents.runtime.operator.ActionTask;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionCoordinator;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.api.operators.StreamOperator;
import org.apache.flink.streaming.api.operators.StreamOperatorParameters;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Tests that {@link ActionExecutionOperator} broadcasts the record/task lifecycle events to
 * injected {@link TaskLifecycleListener}s in the expected order, independently of any particular
 * listener implementation.
 */
public class TaskLifecycleListenerNotificationTest {

    @BeforeEach
    void resetRecording() {
        RecordingListener.EVENTS.clear();
    }

    private static AgentPlan planForEngine(Agent agent, boolean parallel) throws Exception {
        if (parallel) {
            assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        }
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        return new AgentPlan(agent, config);
    }

    private static FlinkAgentsMetricGroupImpl metrics(ActionExecutionOperator<?, ?> operator)
            throws Exception {
        Field field = ActionExecutionOperator.class.getDeclaredField("metricGroup");
        field.setAccessible(true);
        return (FlinkAgentsMetricGroupImpl) field.get(operator);
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harnessFor(
            AgentPlan plan, ActionStateStore store) throws Exception {
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new TestableOperatorFactory(plan, store),
                (KeySelector<Long, Long>) value -> value,
                TypeInformation.of(Long.class));
    }

    private static void expectWorkerToMailboxHandoff(List<String> expected, boolean parallel) {
        if (parallel) {
            expected.add("transferred:handleInput->handleInput");
        }
    }

    /** Plain listener that records every lifecycle notification it receives. */
    public static class RecordingListener implements TaskLifecycleListener {

        static final List<String> EVENTS = new CopyOnWriteArrayList<>();

        private final Object recordedKey;

        RecordingListener() {
            this(null);
        }

        RecordingListener(Object recordedKey) {
            this.recordedKey = recordedKey;
        }

        private void record(Object key, String event) {
            if (recordedKey == null || recordedKey.equals(key)) {
                EVENTS.add(event);
            }
        }

        @Override
        public void onRecordStart(Object key) {
            record(key, "recordStart:" + key);
        }

        @Override
        public void onActionPrepared(ActionTask task) {
            record(task.getKey(), "prepared:" + task.getAction().getName());
        }

        @Override
        public void onActionStarted(ActionTask task) {
            record(task.getKey(), "started:" + task.getAction().getName());
        }

        @Override
        public void onActionTransferred(ActionTask from, ActionTask to) {
            record(
                    from.getKey(),
                    "transferred:" + from.getAction().getName() + "->" + to.getAction().getName());
        }

        @Override
        public void onActionFinishing(ActionTask task) {
            record(task.getKey(), "finishing:" + task.getAction().getName());
        }

        @Override
        public void onActionFinished(ActionTask task) {
            record(task.getKey(), "finished:" + task.getAction().getName());
        }

        @Override
        public void onActionReused(ActionTask task) {
            record(task.getKey(), "reused:" + task.getAction().getName());
        }

        @Override
        public void onActionFailed(ActionTask task, Throwable error) {
            record(task.getKey(), "failed:" + task.getAction().getName());
        }

        @Override
        public void onRecordFinished(Object key) {
            record(key, "recordFinished:" + key);
        }
    }

    /** Agent with a plain synchronous action. */
    public static class SyncAgent extends Agent {

        @org.apache.flink.agents.api.annotation.Action(EventType.InputEvent)
        public static void handleInput(Event event, RunnerContext context) {
            Long input = (Long) InputEvent.fromEvent(event).getInput();
            context.sendEvent(new OutputEvent(input * 2));
        }
    }

    /** Agent whose input action suspends on a durable async call, forcing a task transfer. */
    public static class AsyncAgent extends Agent {
        private static CountDownLatch allow;

        @org.apache.flink.agents.api.annotation.Action(EventType.InputEvent)
        public static void handleInput(Event event, RunnerContext context) throws Exception {
            Long input = (Long) InputEvent.fromEvent(event).getInput();
            Long result =
                    context.durableExecuteAsync(
                                    new DurableCallable<Long>() {
                                        @Override
                                        public String getId() {
                                            return "lifecycle-notification";
                                        }

                                        @Override
                                        public Class<Long> getResultClass() {
                                            return Long.class;
                                        }

                                        @Override
                                        public Long call() {
                                            try {
                                                assertThat(allow.await(10, TimeUnit.SECONDS))
                                                        .isTrue();
                                            } catch (InterruptedException e) {
                                                Thread.currentThread().interrupt();
                                            }
                                            return input * 2;
                                        }
                                    })
                            .await();
            context.sendEvent(new OutputEvent(context.executeAsync(() -> result).await()));
        }
    }

    @ParameterizedTest(name = "parallel={0}")
    @ValueSource(booleans = {false, true})
    void recordStartAndFinishedPairAroundSyncTasks(boolean parallel) throws Exception {
        AgentPlan plan = planForEngine(new SyncAgent(), parallel);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            operator.addTaskLifecycleListener(new RecordingListener());

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<String> expectedRound =
                    new ArrayList<>(
                            List.of(
                                    "recordStart:7",
                                    "prepared:handleInput",
                                    "started:handleInput"));
            expectWorkerToMailboxHandoff(expectedRound, parallel);
            expectedRound.addAll(
                    List.of("finishing:handleInput", "finished:handleInput", "recordFinished:7"));
            assertThat(RecordingListener.EVENTS).containsExactlyElementsOf(expectedRound);

            // A second record on the same key starts and finishes its own round.
            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<String> expectedRecords = new ArrayList<>(expectedRound);
            expectedRecords.addAll(expectedRound);
            assertThat(RecordingListener.EVENTS).containsExactlyElementsOf(expectedRecords);
            assertThat(testHarness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly(14L, 14L);
        }
    }

    /**
     * Exposes the test-only {@link ActionExecutionOperatorFactory} constructor, which is
     * package-private to the operator package, to tests in this package.
     */
    private static class TestableOperatorFactory
            extends ActionExecutionOperatorFactory<Long, Object> {

        TestableOperatorFactory(AgentPlan agentPlan, ActionStateStore actionStateStore) {
            super(agentPlan, true, actionStateStore);
        }
    }

    /**
     * Registers listeners on the operator right after creation, before {@code initializeState} and
     * {@code open} run, so notifications emitted while resuming in-flight work during {@code open}
     * are captured as well.
     */
    private static class ListenerInjectingOperatorFactory
            extends ActionExecutionOperatorFactory<Long, Object> {

        private final List<TaskLifecycleListener> listeners;

        ListenerInjectingOperatorFactory(AgentPlan agentPlan, TaskLifecycleListener listener) {
            super(agentPlan, true);
            this.listeners = new ArrayList<>();
            this.listeners.add(listener);
        }

        @Override
        public <T extends StreamOperator<Object>> T createStreamOperator(
                StreamOperatorParameters<Object> parameters) {
            T operator = super.createStreamOperator(parameters);
            ActionExecutionOperator<Long, Object> actionOperator =
                    (ActionExecutionOperator<Long, Object>) operator;
            listeners.forEach(actionOperator::addTaskLifecycleListener);
            return operator;
        }
    }

    /**
     * Listener that captures the durable action-state picture observed at {@code onActionFinishing}
     * and {@code onActionFinished} time, so the test can assert the finishing notification arrives
     * before the completed state is persisted and the finished notification after.
     */
    private static class CompletionStateObservingListener implements TaskLifecycleListener {

        private final InMemoryActionStateStore store;
        private final List<String> events = new CopyOnWriteArrayList<>();
        private volatile Integer stateCountAtFinishing = null;
        private volatile Boolean anyStateCompletedAtFinishing = null;
        private volatile Boolean anyStateCompletedAtFinished = null;

        CompletionStateObservingListener(InMemoryActionStateStore store) {
            this.store = store;
        }

        @Override
        public void onActionStarted(ActionTask task) {
            events.add("started:" + task.getAction().getName());
        }

        @Override
        public void onActionFinishing(ActionTask task) {
            List<ActionState> states = currentStates();
            stateCountAtFinishing = states.size();
            anyStateCompletedAtFinishing = states.stream().anyMatch(ActionState::isCompleted);
            events.add("finishing:" + task.getAction().getName());
        }

        @Override
        public void onActionFinished(ActionTask task) {
            anyStateCompletedAtFinished =
                    currentStates().stream().anyMatch(ActionState::isCompleted);
            events.add("finished:" + task.getAction().getName());
        }

        private List<ActionState> currentStates() {
            return store.getKeyedActionStates().values().stream()
                    .flatMap(perKey -> perKey.values().stream())
                    .collect(java.util.stream.Collectors.toList());
        }
    }

    @ParameterizedTest(name = "parallel={0}")
    @ValueSource(booleans = {false, true})
    void actionFinishingIsNotifiedBeforeAndFinishedAfterCompletedStateIsDurable(boolean parallel)
            throws Exception {
        AgentPlan plan = planForEngine(new SyncAgent(), parallel);
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new TestableOperatorFactory(plan, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            CompletionStateObservingListener listener =
                    new CompletionStateObservingListener(actionStateStore);
            operator.addTaskLifecycleListener(listener);

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            assertThat(listener.events)
                    .containsExactly(
                            "started:handleInput", "finishing:handleInput", "finished:handleInput");
            // The action state was initialized before the invocation, but the finishing
            // notification must arrive before the completed state is persisted, so the
            // listener still sees an uncompleted state at notification time.
            assertThat(listener.stateCountAtFinishing).isEqualTo(1);
            assertThat(listener.anyStateCompletedAtFinishing).isFalse();
            // The finished notification arrives after the completed state is durable.
            assertThat(listener.anyStateCompletedAtFinished).isTrue();

            // After processing finishes, the durable state records the completion.
            assertThat(
                            actionStateStore.getKeyedActionStates().values().stream()
                                    .flatMap(perKey -> perKey.values().stream())
                                    .allMatch(ActionState::isCompleted))
                    .isTrue();
        }
    }

    @ParameterizedTest(name = "original parallel={0}, replay parallel={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void replayOfCompletedActionEmitsPreparedAndReusedPair(
            boolean originalParallel, boolean replayParallel) throws Exception {
        AgentPlan originalPlan = planForEngine(new SyncAgent(), originalParallel);
        AgentPlan replayPlan = planForEngine(new SyncAgent(), replayParallel);
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);

        // First execution runs the action and persists its completed state.
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new TestableOperatorFactory(originalPlan, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();
        }

        // Replay the same input against the persisted completed state: the invocation is
        // skipped, but the prepared/reused pair must still be emitted so listener bookkeeping
        // that opened on preparation is closed on the reuse path as well.
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new TestableOperatorFactory(replayPlan, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            operator.addTaskLifecycleListener(new RecordingListener());

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<String> expected =
                    new ArrayList<>(List.of("recordStart:7", "prepared:handleInput"));
            expectWorkerToMailboxHandoff(expected, replayParallel);
            expected.addAll(List.of("reused:handleInput", "recordFinished:7"));
            assertThat(RecordingListener.EVENTS).containsExactlyElementsOf(expected);
            assertThat(testHarness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly(14L);
        }
    }

    /** Agent with no actions at all; input records trigger nothing. */
    public static class EmptyAgent extends Agent {}

    @ParameterizedTest(name = "restore parallel={0}")
    @ValueSource(booleans = {false, true})
    void restoresPendingMailboxTask(boolean restoreParallel) throws Exception {
        AgentPlan originalPlan = planForEngine(new SyncAgent(), false);
        AgentPlan restoredPlan = planForEngine(new SyncAgent(), restoreParallel);
        OperatorSubtaskState snapshot;

        // First execution: admit the record but snapshot before its tasks run, so the record
        // is in flight (processing key + pending task) at snapshot time.
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(originalPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            testHarness.processElement(new StreamRecord<>(7L));
            snapshot = testHarness.snapshot(1L, 1L);
        }

        // Restore: the in-flight record resumes during open(), and its record start is
        // re-emitted to align with the replayed task-level callbacks, giving listeners a
        // paired bracket for the replayed round.
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ListenerInjectingOperatorFactory(restoredPlan, new RecordingListener()),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.initializeState(snapshot);
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            operator.waitInFlightEventsFinished();

            List<String> expected =
                    new ArrayList<>(
                            List.of(
                                    "recordStart:7",
                                    "prepared:handleInput",
                                    "started:handleInput"));
            expectWorkerToMailboxHandoff(expected, restoreParallel);
            expected.addAll(
                    List.of("finishing:handleInput", "finished:handleInput", "recordFinished:7"));
            assertThat(RecordingListener.EVENTS).containsExactlyElementsOf(expected);
            assertThat(testHarness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly(14L);
        }
    }

    /**
     * Agent whose input action parks inside a durable async call. On the parallel engine that parks
     * the worker holding it, which is how a test fills the pool and leaves a later task queued.
     */
    public static class ParkingAgent extends Agent {

        static volatile CountDownLatch waiting;
        static volatile CountDownLatch allow;

        static void resetFixture(int waitingCount) {
            waiting = new CountDownLatch(waitingCount);
            allow = new CountDownLatch(1);
        }

        @org.apache.flink.agents.api.annotation.Action(EventType.InputEvent)
        public static void handleInput(Event event, RunnerContext context) throws Exception {
            Long input = (Long) InputEvent.fromEvent(event).getInput();
            // Count the action before awaiting; its callable may still be queued in the pool.
            waiting.countDown();
            Long result =
                    context.durableExecuteAsync(
                                    new DurableCallable<Long>() {
                                        @Override
                                        public String getId() {
                                            return "parking";
                                        }

                                        @Override
                                        public Class<Long> getResultClass() {
                                            return Long.class;
                                        }

                                        @Override
                                        public Long call() {
                                            try {
                                                allow.await();
                                            } catch (InterruptedException e) {
                                                Thread.currentThread().interrupt();
                                            }
                                            return input * 2;
                                        }
                                    })
                            .await();
            context.sendEvent(new OutputEvent(result));
        }
    }

    @Test
    @Timeout(30)
    void replayDoesNotInheritDurableContextFromAParkedAction() throws Exception {
        // A worker can park on JDK 11 and a serial continuation can yield on JDK 21.
        boolean parallel = !ContinuationActionExecutor.isContinuationSupported();
        AgentPlan plan = planForEngine(new ParkingAgent(), parallel);
        InMemoryActionStateStore store = new InMemoryActionStateStore(false);
        ParkingAgent.resetFixture(0);
        ParkingAgent.allow.countDown();
        try (var harness = harnessFor(plan, store)) {
            harness.open();
            harness.processElement(new StreamRecord<>(7L));
            ((ActionExecutionOperator<?, ?>) harness.getOperator()).waitInFlightEventsFinished();
        }

        ParkingAgent.resetFixture(1);
        try (var harness = harnessFor(plan, store)) {
            harness.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) harness.getOperator();
            List<Boolean> boundDuringReplay = new CopyOnWriteArrayList<>();
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        @Override
                        public void onActionPrepared(ActionTask task) {
                            if (task.getKey().equals(7L)) {
                                boundDuringReplay.add(
                                        task.getRunnerContext().getDurableExecutionContext()
                                                != null);
                            }
                        }

                        @Override
                        public void onActionReused(ActionTask task) {
                            boundDuringReplay.add(
                                    task.getRunnerContext().getDurableExecutionContext() != null);
                            ParkingAgent.allow.countDown();
                        }
                    });
            try {
                harness.processElement(new StreamRecord<>(1L));
                if (parallel) {
                    assertThat(ParkingAgent.waiting.await(5, TimeUnit.SECONDS)).isTrue();
                }
                harness.processElement(new StreamRecord<>(7L));
                operator.waitInFlightEventsFinished();
            } finally {
                ParkingAgent.allow.countDown();
            }
            assertThat(boundDuringReplay).containsExactly(false, false);
            assertThat(harness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly(14L, 2L);
        }
    }

    @ParameterizedTest(name = "queued={0}, restore parallel={1}")
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    @Timeout(30)
    void restoresParallelSnapshot(boolean queued, boolean restoreParallel) throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        int numAsyncThreads = 1;
        // Park every worker so the snapshot contains both pulled and still-queued tasks.
        int workers = ParallelExecutionCoordinator.workerCeiling(numAsyncThreads);
        long queuedKey = workers + 1L;
        long recordedKey = queued ? queuedKey : 1L;
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, true);
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, numAsyncThreads);
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, workers + 2);
        AgentPlan plan = new AgentPlan(new ParkingAgent(), config);

        // Snapshot while all workers remain parked: every admitted record must be restored.
        OperatorSubtaskState snapshot;
        ParkingAgent.resetFixture(workers);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            for (long key = 1; key <= workers; key++) {
                testHarness.processElement(new StreamRecord<>(key));
            }
            assertThat(ParkingAgent.waiting.await(5, TimeUnit.SECONDS)).isTrue();
            testHarness.processElement(new StreamRecord<>(queuedKey));

            operator.prepareSnapshotPreBarrier(1L);
            snapshot = testHarness.snapshot(1L, 1L);
            assertThat(testHarness.getRecordOutput()).isEmpty();
            ParkingAgent.allow.countDown();
            operator.waitInFlightEventsFinished();
        } finally {
            ParkingAgent.allow.countDown();
        }

        // Phase 2: the restored round opens its bracket before dispatching, so the record start
        // precedes every action callback the resumed task emits and the bracket closes on it.
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, restoreParallel);
        ParkingAgent.resetFixture(1);
        if (!restoreParallel) {
            // Open the latch before the JDK 11 mailbox waits for the async result.
            ParkingAgent.allow.countDown();
        }
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restored =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ListenerInjectingOperatorFactory(
                                plan, new RecordingListener(recordedKey)),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            restored.initializeState(snapshot);
            restored.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) restored.getOperator();
            if (restoreParallel) {
                assertThat(ParkingAgent.waiting.await(5, TimeUnit.SECONDS)).isTrue();
                ParkingAgent.allow.countDown();
            }
            operator.waitInFlightEventsFinished();

            List<String> prefix =
                    new ArrayList<>(List.of("recordStart:" + recordedKey, "prepared:handleInput"));
            if (queued) {
                prefix.add("started:handleInput");
            }
            // A restored call may complete before its worker needs to wait.
            assertAsyncLifecycle(prefix, recordedKey, restoreParallel);
            List<StreamRecord<Object>> output =
                    (List<StreamRecord<Object>>) restored.getRecordOutput();
            List<Long> expectedOutput = new ArrayList<>();
            for (long key = 1; key <= queuedKey; key++) {
                expectedOutput.add(key * 2);
            }
            assertThat(output)
                    .extracting(StreamRecord::getValue)
                    .containsExactlyInAnyOrderElementsOf(expectedOutput);
        } finally {
            ParkingAgent.allow.countDown();
        }
    }

    @Test
    void resumedInFlightRecordCountsAsOneActiveInputRun() throws Exception {
        AgentConfiguration serialConfig = new AgentConfiguration();
        serialConfig.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        AgentPlan plan = new AgentPlan(new SyncAgent(), serialConfig);
        OperatorSubtaskState snapshot;

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            testHarness.processElement(new StreamRecord<>(7L));
            snapshot = testHarness.snapshot(1L, 1L);
        }

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.initializeState(snapshot);
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            FlinkAgentsMetricGroupImpl metricGroup = metrics(operator);

            assertThat(
                            ((Number) metricGroup.getGauge("numOfActiveInputRuns").getValue())
                                    .longValue())
                    .isEqualTo(1L);

            operator.waitInFlightEventsFinished();

            assertThat(
                            ((Number) metricGroup.getGauge("numOfActiveInputRuns").getValue())
                                    .longValue())
                    .isZero();
        }
    }

    @ParameterizedTest(name = "parallel={0}")
    @ValueSource(booleans = {false, true})
    void recordWithoutTriggeredActionsStillEmitsTheRecordBracket(boolean parallel)
            throws Exception {
        AgentPlan plan = planForEngine(new EmptyAgent(), parallel);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            operator.addTaskLifecycleListener(new RecordingListener());

            testHarness.processElement(new StreamRecord<>(3L));
            operator.waitInFlightEventsFinished();

            // The record was admitted and retired even though no task was ever created, so the
            // bracket still closes -- with nothing between its two ends, since the internal noop
            // that retires the round on the parallel engine reports no action callback.
            assertThat(RecordingListener.EVENTS)
                    .containsExactly("recordStart:3", "recordFinished:3");
        }
    }

    @ParameterizedTest(name = "parallel={0}")
    @ValueSource(booleans = {false, true})
    void asyncActionPairsEachSuspensionWithPreparationBeforeMailboxHandoff(boolean parallel)
            throws Exception {
        AgentPlan plan = planForEngine(new AsyncAgent(), parallel);
        boolean cooperative = ContinuationActionExecutor.isContinuationSupported();
        AsyncAgent.allow = new CountDownLatch(cooperative || parallel ? 1 : 0);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            operator.addTaskLifecycleListener(
                    new RecordingListener() {
                        @Override
                        public void onActionTransferred(ActionTask from, ActionTask to) {
                            super.onActionTransferred(from, to);
                            // Keep the first call pending until the engine actually suspends.
                            AsyncAgent.allow.countDown();
                        }
                    });

            testHarness.processElement(new StreamRecord<>(5L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(10L);

            List<String> prefix =
                    List.of("recordStart:5", "prepared:handleInput", "started:handleInput");
            if (cooperative || parallel) {
                assertThat(RecordingListener.EVENTS)
                        .containsSubsequence(
                                "transferred:handleInput->handleInput", "prepared:handleInput");
            }
            assertAsyncLifecycle(prefix, 5L, parallel);
        } finally {
            AsyncAgent.allow.countDown();
        }
    }

    private static void assertAsyncLifecycle(List<String> prefix, long key, boolean parallel) {
        List<String> events = RecordingListener.EVENTS;
        List<String> suffix = new ArrayList<>();
        expectWorkerToMailboxHandoff(suffix, parallel);
        suffix.addAll(
                List.of("finishing:handleInput", "finished:handleInput", "recordFinished:" + key));
        assertThat(events)
                .startsWith(prefix.toArray(new String[0]))
                .endsWith(suffix.toArray(new String[0]));
        List<String> transfers = events.subList(prefix.size(), events.size() - suffix.size());
        if (!parallel && !ContinuationActionExecutor.isContinuationSupported()) {
            assertThat(transfers).isEmpty();
        }
        assertThat(transfers.size() % 2).isZero();
        for (int i = 0; i < transfers.size(); i += 2) {
            assertThat(transfers.get(i)).isEqualTo("transferred:handleInput->handleInput");
            assertThat(transfers.get(i + 1)).isEqualTo("prepared:handleInput");
        }
    }

    /** Agent whose action always fails, exercising the failure notification path. */
    public static class FailingAgent extends Agent {

        @org.apache.flink.agents.api.annotation.Action(EventType.InputEvent)
        public static void handleInput(Event event, RunnerContext context) {
            throw new IllegalStateException("action boom");
        }
    }

    /** The first task parks until the next task for the same key runs. FIFO commits it first. */
    public static class OverlappingAgent extends Agent {
        static CountDownLatch second;
        static boolean first;
        static boolean failOnTransfer;

        @org.apache.flink.agents.api.annotation.Action(EventType.InputEvent)
        public static void one(Event event, RunnerContext context) throws Exception {
            runAction(context);
        }

        @org.apache.flink.agents.api.annotation.Action(EventType.InputEvent)
        public static void two(Event event, RunnerContext context) throws Exception {
            runAction(context);
        }

        private static void runAction(RunnerContext context) throws Exception {
            if (first) {
                first = false;
                assertThat(context.executeAsync(() -> second.await(10, TimeUnit.SECONDS)).await())
                        .isTrue();
            } else {
                second.countDown();
                if (!failOnTransfer) {
                    throw new IllegalStateException("second task failed");
                }
            }
        }
    }

    @ParameterizedTest(name = "failOnTransfer={0}")
    @ValueSource(booleans = {false, true})
    @Timeout(30)
    void workerFailureRestoresItsOwnContextAfterAnEarlierCommit(boolean failOnTransfer)
            throws Exception {
        AgentPlan plan = planForEngine(new OverlappingAgent(), true);
        OverlappingAgent.first = true;
        OverlappingAgent.failOnTransfer = failOnTransfer;
        OverlappingAgent.second = new CountDownLatch(1);
        List<String> failedTask = new CopyOnWriteArrayList<>();
        List<String> boundTask = new CopyOnWriteArrayList<>();
        List<Object> durableContexts = new CopyOnWriteArrayList<>();
        try (var harness = harnessFor(plan, new InMemoryActionStateStore(false))) {
            if (failOnTransfer) {
                // Each queued task gets its own event, so only the second task's hash changes.
                harness.setStateBackend(new EmbeddedRocksDBStateBackend());
            }
            harness.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) harness.getOperator();
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        private ActionTask firstTask;

                        @Override
                        public void onActionStarted(ActionTask task) {
                            if (firstTask == null) {
                                firstTask = task;
                            } else {
                                durableContexts.add(
                                        task.getRunnerContext().getDurableExecutionContext());
                            }
                        }

                        @Override
                        public void onActionTransferred(ActionTask from, ActionTask to) {
                            if (failOnTransfer && from != firstTask) {
                                from.getEvent().getAttributes().put("transfer", "failed");
                                throw new IllegalStateException("second task failed");
                            }
                        }

                        @Override
                        public void onActionFailed(ActionTask task, Throwable error) {
                            failedTask.add(task.getAction().getName());
                            boundTask.add(task.getRunnerContext().getActionName());
                            durableContexts.add(
                                    task.getRunnerContext().getDurableExecutionContext());
                        }
                    });
            assertThatThrownBy(
                            () -> {
                                harness.processElement(new StreamRecord<>(7L));
                                operator.waitInFlightEventsFinished();
                            })
                    .hasRootCauseMessage("second task failed");
            assertThat(failedTask).hasSize(1);
            assertThat(boundTask).containsExactlyElementsOf(failedTask);
            assertThat(durableContexts).hasSize(2).doesNotContainNull();
            assertThat(durableContexts.get(1)).isSameAs(durableContexts.get(0));
            assertThat(metrics(operator).getCounter("numOfInputRunsFailed").getCount()).isOne();
        }
    }

    @ParameterizedTest(name = "parallel={0}")
    @ValueSource(booleans = {false, true})
    void failedActionNotifiesFailureWithoutTerminalSuccessCallbacks(boolean parallel)
            throws Exception {
        AgentPlan plan = planForEngine(new FailingAgent(), parallel);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            operator.addTaskLifecycleListener(new RecordingListener());

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> {
                                testHarness.processElement(new StreamRecord<>(7L));
                                operator.waitInFlightEventsFinished();
                            })
                    .hasStackTraceContaining("action boom");

            // The failure notification replaces the finishing/finished/recordFinished tail.
            List<String> expected =
                    new ArrayList<>(
                            List.of(
                                    "recordStart:7",
                                    "prepared:handleInput",
                                    "started:handleInput"));
            expectWorkerToMailboxHandoff(expected, parallel);
            expected.add("failed:handleInput");
            assertThat(RecordingListener.EVENTS).containsExactlyElementsOf(expected);
        }
    }
}
