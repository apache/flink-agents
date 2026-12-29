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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQueryResult;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.CallResult;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.operator.parallel.ActionTaskLifecycleException;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Unit tests for durable execution in {@link RunnerContextImpl}. */
class RunnerContextImplDurableExecuteTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private FlinkAgentsMetricGroupImpl metricGroup;
    private AtomicInteger persistCallCount;
    private ActionState lastPersistedState;

    @BeforeEach
    void setUp() {
        metricGroup =
                new FlinkAgentsMetricGroupImpl(
                        UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup());
        persistCallCount = new AtomicInteger();
        lastPersistedState = null;
    }

    @AfterEach
    void clearInterruptStatus() {
        // Prevents a leftover interrupt flag (e.g. if an assertion below one of the interruption
        // tests ever fails before consuming it) from leaking into an unrelated later test.
        Thread.interrupted();
    }

    @Test
    void rejectsOffMailboxCallLookupWithoutDurableContext() {
        IllegalStateException offMailbox = new IllegalStateException("Not on the mailbox thread");
        RunnerContextImpl context =
                new RunnerContextImpl(
                        null,
                        () -> {
                            throw offMailbox;
                        },
                        new AgentPlan(Map.of()),
                        null,
                        "test-job",
                        null,
                        false);

        assertSame(
                offMailbox,
                assertThrows(IllegalStateException.class, context::getCurrentCallResultFields));
    }

    @Test
    void testDurableExecuteLegacyCall() throws Exception {
        RunnerContextImpl context = createContext(new ActionState(null));
        TestDurableCallable<String> callable =
                new TestDurableCallable<>("legacy-call", String.class, () -> "ok");

        String result = context.durableExecute(callable);

        assertEquals("ok", result);
        assertEquals(1, callable.getCallCount());
        assertEquals(1, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
        assertEquals(1, context.getDurableExecutionContext().getActionState().getCallResultCount());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
        assertSame(context.getDurableExecutionContext().getActionState(), lastPersistedState);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replaysVectorStoreQueryResult(boolean asyncReplay) throws Exception {
        List<Document> documents =
                List.of(
                        new Document("first", Map.of("page", 1), "a", new float[] {1, 2}, 0.8f),
                        new Document("second", Map.of(), "b"));
        TestDurableCallable<VectorStoreQueryResult> query =
                new TestDurableCallable<>(
                        "rag-async",
                        VectorStoreQueryResult.class,
                        () -> new VectorStoreQueryResult(documents));
        RunnerContextImpl context = createContext(new ActionState(null));
        context.durableExecute(query);

        RunnerContextImpl replay = createContext(restoreLastPersistedState());
        VectorStoreQueryResult result =
                asyncReplay
                        ? replay.durableExecuteAsync(query).await()
                        : replay.durableExecute(query);

        assertEquals(documents, result.getDocuments());
        assertEquals(1, query.getCallCount());
    }

    @Test
    void failedChatOutcomeReplaysThroughRuntimeState() throws Exception {
        RunnerContextImpl context = createContext(new ActionState(new Event("test")));
        org.apache.flink.agenticstreams.plan.actions.ChatModelInvoker.InvocationOutcome outcome =
                new org.apache.flink.agenticstreams.plan.actions.ChatModelInvoker
                        .InvocationOutcome();
        outcome.error = "IllegalArgumentException: invalid model";
        TestDurableCallable<
                        org.apache.flink.agenticstreams.plan.actions.ChatModelInvoker
                                .InvocationOutcome>
                callable =
                        new TestDurableCallable<>(
                                "chat:model",
                                org.apache.flink.agenticstreams.plan.actions.ChatModelInvoker
                                        .InvocationOutcome.class,
                                () -> outcome);
        context.durableExecute(callable);
        ActionState restored =
                org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde.deserialize(
                        org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde
                                .serialize(lastPersistedState));
        RunnerContextImpl replay = createContext(restored);
        assertEquals(outcome.error, replay.durableExecute(callable).error);
        assertEquals(1, callable.getCallCount());
        assertEquals(1, persistCallCount.get());
    }

    @Test
    void structuredFailureReplaysWithItsTypeAndFields() throws Exception {
        RunnerContextImpl context = createContext(new ActionState(new Event("test")));
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "task-call",
                        String.class,
                        () -> {
                            throw new TaskFailure("task-1", "timed out");
                        });
        assertThrows(TaskFailure.class, () -> context.durableExecute(callable));

        RunnerContextImpl replay = createContext(restoreLastPersistedState());
        TaskFailure replayed =
                assertThrows(TaskFailure.class, () -> replay.durableExecute(callable));

        assertEquals("task-1", replayed.getTaskId());
        assertEquals("timed out", replayed.getMessage());
        assertEquals(1, callable.getCallCount());
    }

    @Test
    void unserializableFailureReplaysFromItsClassAndMessage() throws Exception {
        RunnerContextImpl context = createContext(new ActionState(new Event("test")));
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "unserializable-call",
                        String.class,
                        () -> {
                            throw new UnserializableFailure("no handle");
                        });
        assertThrows(UnserializableFailure.class, () -> context.durableExecute(callable));

        RunnerContextImpl replay = createContext(restoreLastPersistedState());
        UnserializableFailure replayed =
                assertThrows(UnserializableFailure.class, () -> replay.durableExecute(callable));

        assertEquals("no handle", replayed.getMessage());
        assertEquals(1, callable.getCallCount());
    }

    @Test
    void unreadableSerializedFailureReplaysFromItsClassAndMessage() throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(
                new CallResult(
                        "corrupt-call",
                        null,
                        OBJECT_MAPPER.writeValueAsBytes(
                                new RunnerContextImpl.DurableExecutionException(
                                        IllegalStateException.class.getName(),
                                        "recorded",
                                        new byte[] {1, 2, 3}))));
        RunnerContextImpl replay = createContext(actionState);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "corrupt-call", String.class, () -> fail("replay should not execute"));

        IllegalStateException replayed =
                assertThrows(IllegalStateException.class, () -> replay.durableExecute(callable));

        assertEquals("recorded", replayed.getMessage());
        assertEquals(0, callable.getCallCount());
    }

    @Test
    void nullResultReplaysThroughRuntimeStateWithoutReExecution() throws Exception {
        RunnerContextImpl context = createContext(new ActionState(new Event("test")));
        TestDurableCallable<Void> callable =
                new TestDurableCallable<>("void-call", Void.class, () -> null);
        assertNull(context.durableExecute(callable));

        ActionState restored =
                org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde.deserialize(
                        org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde
                                .serialize(lastPersistedState));
        RunnerContextImpl replay = createContext(restored);

        assertNull(replay.durableExecute(callable));
        assertEquals(1, callable.getCallCount());
        assertEquals(1, persistCallCount.get());
        assertEquals(1, replay.getDurableExecutionContext().getCurrentCallIndex());
        assertEquals(1, replay.getDurableExecutionContext().getActionState().getCallResultCount());
    }

    @Test
    void testDurableExecuteCompletionOnlyDoesNotPersistInterruption() {
        RunnerContextImpl context = createContext(new ActionState(null));
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "legacy-call",
                        String.class,
                        () -> {
                            throw new InterruptedException("cancelled");
                        });

        // Clear any interrupt status left over from a previous test before asserting on it below.
        Thread.interrupted();

        assertThrows(InterruptedException.class, () -> context.durableExecute(callable));

        assertTrue(Thread.interrupted(), "interrupt status should be restored on the thread");
        // A cancellation must not be finalized as a durable success or failure: the slot stays
        // unfinished so recovery re-executes the call instead of replaying a stale interruption.
        assertEquals(0, persistCallCount.get());
        assertEquals(0, context.getDurableExecutionContext().getActionState().getCallResultCount());
    }

    @Test
    void testDurableExecuteCompletionOnlyReExecutesPendingSlotDoesNotPersistInterruption() {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("tool-call"));
        RunnerContextImpl context = createContext(actionState);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "tool-call",
                        String.class,
                        () -> {
                            throw new InterruptedException("cancelled");
                        });

        Thread.interrupted();

        assertThrows(InterruptedException.class, () -> context.durableExecute(callable));

        assertTrue(Thread.interrupted(), "interrupt status should be restored on the thread");
        assertEquals(0, persistCallCount.get());
        CallResult pending =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(pending.isPending(), "interrupted pending slot should remain unfinalized");
    }

    @Test
    void interruptionDuringResultSerializationLeavesTheCallPending() {
        class InterruptedResult {
            public String getValue() throws InterruptedException {
                throw new InterruptedException();
            }
        }
        ActionState state = new ActionState(null);
        RunnerContextImpl context = createContext(state);
        var call =
                new TestReconcilableCallable<>(
                        "call",
                        InterruptedResult.class,
                        InterruptedResult::new,
                        () -> fail("a new call must not reconcile"));

        JsonProcessingException failure =
                assertThrows(JsonProcessingException.class, () -> context.durableExecute(call));
        assertInstanceOf(InterruptedException.class, failure.getCause());
        assertTrue(Thread.interrupted());
        assertTrue(state.getCallResult(0).isPending());
    }

    @Test
    void frameworkFaultIsNotPersistedAsADurableFailure() {
        RunnerContextImpl context = createContext(new ActionState(null));
        UncapturableException fault =
                ActionTaskLifecycleException.suspendFailed(new IllegalStateException("no context"));
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "tool-call",
                        String.class,
                        () -> {
                            throw fault;
                        });

        UncapturableException thrown =
                assertThrows(UncapturableException.class, () -> context.durableExecute(callable));

        assertSame(fault, thrown, "the shell must reach the caller with its marker intact");
        assertEquals(0, persistCallCount.get());
        assertEquals(0, context.getDurableExecutionContext().getActionState().getCallResultCount());
    }

    @Test
    void frameworkFaultArrivingWrappedIsNotPersistedAsADurableFailure() {
        RunnerContextImpl context = createContext(new ActionState(null));
        UncapturableException fault =
                ActionTaskLifecycleException.resumeFailed(
                        new IllegalStateException("no context"), null);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "tool-call",
                        String.class,
                        () -> {
                            throw new ExecutionException(fault);
                        });

        ExecutionException thrown =
                assertThrows(ExecutionException.class, () -> context.durableExecute(callable));

        assertSame(fault, thrown.getCause());
        assertEquals(0, persistCallCount.get());
        assertEquals(0, context.getDurableExecutionContext().getActionState().getCallResultCount());
    }

    @Test
    void frameworkFaultLeavesTheReconcilableSlotForRecoveryToRerun() throws Exception {
        RunnerContextImpl context = createContext(new ActionState(null));
        UncapturableException fault =
                ActionTaskLifecycleException.suspendFailed(new IllegalStateException("no context"));
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> {
                            throw fault;
                        },
                        () -> fail("reconcile should not be called on initial execution"));

        assertThrows(UncapturableException.class, () -> context.durableExecute(callable));

        // Reserving the slot is all that is written, so a restart drives the call again once the
        // fault is corrected instead of replaying it as a recorded failure.
        assertEquals(1, persistCallCount.get());
        CallResult slot =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(slot.isPending(), "a framework fault must leave the slot unfinalized");

        ActionState restored =
                org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde.deserialize(
                        org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde
                                .serialize(lastPersistedState));
        RunnerContextImpl replay = createContext(restored);
        TestReconcilableCallable<String> recovered =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> fail("a pending slot is reconciled, not re-executed"),
                        () -> "ok");

        assertEquals("ok", replay.durableExecute(recovered));
    }

    @Test
    void testGatherStopsBatchOnInterruptionInsteadOfRecordingFailure() {
        RunnerContextImpl context = createContext(new ActionState(null));
        TestDurableCallable<String> first =
                new TestDurableCallable<>("batch-call-1", String.class, () -> "ok");
        TestDurableCallable<String> second =
                new TestDurableCallable<>(
                        "batch-call-2",
                        String.class,
                        () -> {
                            throw new InterruptedException("cancelled");
                        });
        TestDurableCallable<String> third =
                new TestDurableCallable<>(
                        "batch-call-3",
                        String.class,
                        () -> fail("later callables must not run once the batch is interrupted"));

        Thread.interrupted();

        assertThrows(
                InterruptedException.class,
                () ->
                        context.gather(
                                        List.of(
                                                context.durableExecuteAsync(first),
                                                context.durableExecuteAsync(second),
                                                context.durableExecuteAsync(third)))
                                .await());

        assertTrue(Thread.interrupted(), "interrupt status should be restored on the thread");
        assertEquals(1, first.getCallCount());
        assertEquals(1, second.getCallCount());
        assertEquals(0, third.getCallCount(), "callables after the interrupted one must not run");
        // The completed call is finalized; the interrupted and unstarted calls remain pending.
        assertEquals(3, context.getDurableExecutionContext().getActionState().getCallResultCount());
        assertTrue(
                context.getDurableExecutionContext()
                        .getActionState()
                        .getCallResults()
                        .get(1)
                        .isPending());
        assertTrue(
                context.getDurableExecutionContext()
                        .getActionState()
                        .getCallResults()
                        .get(2)
                        .isPending());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertEquals("batch-call-1", persisted.getFunctionId());
        assertTrue(persisted.isSuccess());
    }

    @Test
    void testDurableExecuteReconcilableSuccessCall() throws Exception {
        RunnerContextImpl context = createContext(new ActionState(null));
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> "ok",
                        () -> fail("reconcile should not be called on initial execution"));

        String result = context.durableExecute(callable);

        assertEquals("ok", result);
        assertEquals(1, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(2, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
    }

    @Test
    void testDurableExecuteAsyncFallsBackToSyncExecution() throws Exception {
        RunnerContextImpl context = createContext(new ActionState(null));
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-async",
                        String.class,
                        () -> "ok",
                        () -> fail("reconcile should not be called on initial async fallback"));

        String result = context.durableExecuteAsync(callable).await();

        assertEquals("ok", result);
        assertEquals(1, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(2, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
    }

    @Test
    void testDurableExecuteReconcilableFailCall() {
        RunnerContextImpl context = createContext(new ActionState(null));
        RuntimeException failure = new RuntimeException("call failed");
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> {
                            throw failure;
                        },
                        () -> fail("reconcile should not be called on initial execution"));

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> context.durableExecute(callable));

        assertSame(failure, thrown);
        assertEquals(1, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(2, persistCallCount.get());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isFailure());
    }

    @Test
    void testDurableExecuteReconcilableReplaySuccess() throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(
                new CallResult("recon-call", OBJECT_MAPPER.writeValueAsBytes("cached")));
        RunnerContextImpl context = createContext(actionState);
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> fail("call should not be re-executed"),
                        () -> fail("reconcile should not be called for terminal slot"));

        String result = context.durableExecute(callable);

        assertEquals("cached", result);
        assertEquals(0, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(0, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testDurableExecuteReconcilableReplayNullSuccess() throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(new CallResult("recon-call", null, null));
        RunnerContextImpl context = createContext(actionState);
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> fail("call should not be re-executed"),
                        () -> fail("reconcile should not be called for terminal slot"));

        assertNull(context.durableExecute(callable));
        assertEquals(0, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(0, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
        assertEquals(1, context.getDurableExecutionContext().getActionState().getCallResultCount());
    }

    @Test
    void testDurableExecuteReconcilableReplayFailure() throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(
                new CallResult(
                        "recon-call",
                        null,
                        OBJECT_MAPPER.writeValueAsBytes(
                                RunnerContextImpl.DurableExecutionException.fromException(
                                        new IllegalStateException("cached failure")))));
        RunnerContextImpl context = createContext(actionState);
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> fail("call should not be re-executed"),
                        () -> fail("reconcile should not be called for terminal slot"));

        Exception thrown = assertThrows(Exception.class, () -> context.durableExecute(callable));

        assertInstanceOf(IllegalStateException.class, thrown);
        assertEquals("cached failure", thrown.getMessage());
        assertEquals(0, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(0, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testDurableExecuteReconcilableReconcileSuccess() throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("recon-call"));
        RunnerContextImpl context = createContext(actionState);
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> fail("call should not be re-executed"),
                        () -> "recovered");

        String result = context.durableExecute(callable);

        assertEquals("recovered", result);
        assertEquals(0, callable.getCallCount());
        assertEquals(1, callable.getReconcileCount());
        assertEquals(1, persistCallCount.get());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testDurableExecuteReconcilableReconcileExceptionPersistsFailure() throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("recon-call"));
        RunnerContextImpl context = createContext(actionState);
        IllegalStateException failure = new IllegalStateException("reconcile unavailable");
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> fail("call should not be re-executed"),
                        () -> {
                            throw failure;
                        });

        IllegalStateException thrown =
                assertThrows(IllegalStateException.class, () -> context.durableExecute(callable));

        assertSame(failure, thrown);
        assertEquals(0, callable.getCallCount());
        assertEquals(1, callable.getReconcileCount());
        assertEquals(1, persistCallCount.get());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isFailure());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testDurableExecuteCompletionOnlyReExecutesPendingSlot() throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("tool-call"));
        RunnerContextImpl context = createContext(actionState);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>("tool-call", String.class, () -> "recovered");

        String result = context.durableExecute(callable);

        assertEquals("recovered", result);
        assertEquals(1, callable.getCallCount());
        assertEquals(1, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
        assertEquals(1, context.getDurableExecutionContext().getActionState().getCallResultCount());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
    }

    @Test
    void testDurableExecuteCompletionOnlyReExecutesPendingSlotAfterBatchReservation()
            throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("tool-call"));
        actionState.addCallResult(CallResult.pending("tool-call"));
        RunnerContextImpl context = createContext(actionState);
        TestDurableCallable<String> first =
                new TestDurableCallable<>("tool-call", String.class, () -> "one");
        TestDurableCallable<String> second =
                new TestDurableCallable<>("tool-call", String.class, () -> "two");

        assertEquals("one", context.durableExecute(first));
        assertEquals("two", context.durableExecute(second));

        assertEquals(1, first.getCallCount());
        assertEquals(1, second.getCallCount());
        assertEquals(2, persistCallCount.get());
        assertEquals(2, context.getDurableExecutionContext().getCurrentCallIndex());
        assertEquals(2, context.getDurableExecutionContext().getActionState().getCallResultCount());
        assertTrue(
                context.getDurableExecutionContext()
                        .getActionState()
                        .getCallResults()
                        .get(0)
                        .isSuccess());
        assertTrue(
                context.getDurableExecutionContext()
                        .getActionState()
                        .getCallResults()
                        .get(1)
                        .isSuccess());
    }

    @Test
    void testDurableExecuteReconcilableMismatchStartsNewCall() throws Exception {
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("stale-call"));
        RunnerContextImpl context = createContext(actionState);
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-call",
                        String.class,
                        () -> "fresh",
                        () -> fail("reconcile should not be called for mismatched slot"));

        String result = context.durableExecute(callable);

        assertEquals("fresh", result);
        assertEquals(1, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(3, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getActionState().getCallResultCount());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertEquals("recon-call", persisted.getFunctionId());
        assertTrue(persisted.isSuccess());
    }

    private ActionState restoreLastPersistedState() throws Exception {
        return org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde.deserialize(
                org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde.serialize(
                        lastPersistedState));
    }

    private RunnerContextImpl createContext(ActionState actionState) {
        RunnerContextImpl context =
                new RunnerContextImpl(
                        metricGroup,
                        () -> {},
                        new AgentPlan(new HashMap<>(), new HashMap<>()),
                        null,
                        "test-job",
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        ActionStatePersister persister =
                (key, sequenceNumber, action, event, state) -> {
                    persistCallCount.incrementAndGet();
                    lastPersistedState = state;
                };
        context.durableExecutionContext =
                new RunnerContextImpl.DurableExecutionContext(
                        "test-key",
                        1L,
                        mock(Action.class),
                        mock(Event.class),
                        actionState,
                        persister);
        return context;
    }
}
