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

package org.apache.flink.agents.runtime.context;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.configuration.Configuration;
import org.apache.flink.agents.api.context.AsyncFuture;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.context.DurableFuture;
import org.apache.flink.agents.api.context.Outcome;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.subagent.BaseDeferredSubagentSetup;
import org.apache.flink.agents.api.subagent.SubagentCall;
import org.apache.flink.agents.api.subagent.SubagentResult;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agents.runtime.actionstate.CallResult;
import org.apache.flink.agents.runtime.async.AsyncExecutorThreadFactory;
import org.apache.flink.agents.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agents.runtime.async.ContinuationContext;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.subagent.SubagentExecutor;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/** Unit tests for async durable execution in {@link JavaRunnerContextImpl}. */
class JavaRunnerContextImplDurableExecuteAsyncTest {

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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deferredSubagentUsesFrameworkMetadataAndReplaysTerminalResult(boolean pending)
            throws Exception {
        ActionState state = new ActionState(null);
        if (pending) {
            state.addCallResult(CallResult.pending("session#call"));
        }
        RecoveryDeferredSetup setup = new RecoveryDeferredSetup();
        try (var executor = new InspectingContinuationActionExecutor()) {
            JavaRunnerContextImpl context = createContext(state, executor);
            var future =
                    SubagentExecutor.create(setup, "test")
                            .submit(context, "prompt", "session", "call");
            assertEquals(0, setup.preparations);
            SubagentResult result = future.await();
            assertEquals(pending ? "reconciled" : "called", result.getResult());
            assertEquals(1, setup.preparations);
            assertEquals(pending ? 0 : 1, setup.calls);
            assertEquals(pending ? 1 : 0, setup.reconciliations);
            assertEquals(1, state.getCallResultCount());
            assertEquals("session#call", state.getCallResult(0).getFunctionId());
            assertTrue(state.getCallResult(0).isSuccess());

            ActionState restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));
            JavaRunnerContextImpl recovered = createContext(restored, executor);
            SubagentResult replayed =
                    SubagentExecutor.create(setup, "test")
                            .submit(recovered, "prompt", "session", "call")
                            .await();
            assertTrue(replayed.isSuccess());
            assertEquals(result.getResult(), replayed.getResult());
            assertEquals(1, setup.preparations);
            assertEquals(pending ? 0 : 1, setup.calls);
            assertEquals(pending ? 1 : 0, setup.reconciliations);
        }
    }

    private static final class RecoveryDeferredSetup extends BaseDeferredSubagentSetup {
        private int preparations;
        private int calls;
        private int reconciliations;

        private RecoveryDeferredSetup() {
            super(
                    ResourceDescriptor.Builder.newBuilder(RecoveryDeferredSetup.class.getName())
                            .build(),
                    null);
        }

        @Override
        public SubagentCall prepare(
                RunnerContext ctx, Object prompt, String sessionId, String callId) {
            preparations++;
            return new SubagentCall() {
                @Override
                public SubagentResult call() {
                    calls++;
                    return SubagentResult.ok("called");
                }

                @Override
                public Callable<SubagentResult> reconciler() {
                    return () -> {
                        reconciliations++;
                        return SubagentResult.ok("reconciled");
                    };
                }
            };
        }
    }

    @Test
    void pendingCallPreparesOnMailboxAndReconcilesBeforeTerminalReplay() throws Exception {
        ActionState state = new ActionState(null);
        state.getCallResults().add(CallResult.pending("prepared"));
        Thread mailbox = Thread.currentThread();
        AtomicInteger preparations = new AtomicInteger();
        try (var executor = new InspectingContinuationActionExecutor()) {
            JavaRunnerContextImpl context = createContext(state, executor);
            var future =
                    context.durableExecuteAsync(
                            "prepared",
                            String.class,
                            () -> {
                                assertSame(mailbox, Thread.currentThread());
                                assertEquals(1, context.getCurrentCallIndex());
                                assertTrue(state.getCallResults().get(0).isPending());
                                preparations.incrementAndGet();
                                return new TestReconcilableCallable<>(
                                        "prepared",
                                        String.class,
                                        () ->
                                                fail(
                                                        "A pending call must reconcile instead of submitting again"),
                                        () -> "reconciled");
                            });
            var batch = context.gather(List.of(future));
            assertEquals(0, preparations.get());
            assertEquals("reconciled", batch.await().get(0).getValue());
            assertTrue(state.getCallResults().get(0).isSuccess());
            assertEquals(1, preparations.get());
            JavaRunnerContextImpl recovered = createContext(state, executor);
            assertEquals(
                    "reconciled",
                    recovered
                            .durableExecuteAsync(
                                    "prepared",
                                    String.class,
                                    () -> fail("Terminal replay must skip preparation"))
                            .await());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"framework", "cancel", "interrupt", "error"})
    void preparationFatalFailureLeavesPendingSlot(String kind) throws Exception {
        Throwable failure;
        switch (kind) {
            case "framework":
                failure = UncapturableException.wrap(new IOException("framework failed"));
                break;
            case "cancel":
                failure = new CancellationException("cancelled");
                break;
            case "interrupt":
                failure = new InterruptedException("interrupted");
                break;
            default:
                failure = new AssertionError("fatal");
        }
        ActionState state = new ActionState(null);
        try (var executor = new InspectingContinuationActionExecutor()) {
            JavaRunnerContextImpl context = createContext(state, executor);
            var future =
                    context.durableExecuteAsync(
                            "prepared",
                            String.class,
                            () -> {
                                if (failure instanceof Error) {
                                    throw (Error) failure;
                                }
                                throw (Exception) failure;
                            });
            Throwable thrown = assertThrows(failure.getClass(), future::await);
            assertSame(failure, thrown);
            assertThat(state.getCallResults())
                    .singleElement()
                    .satisfies(
                            result -> {
                                assertTrue(result.isPending());
                                assertNull(result.getExceptionPayload());
                            });
            assertEquals(kind.equals("interrupt"), Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void terminalPersistenceFailureDoesNotCompleteFuture(boolean preparationFails)
            throws Exception {
        ActionState state = new ActionState(null);
        try (var executor = new InspectingContinuationActionExecutor()) {
            JavaRunnerContextImpl context = createContext(state, executor);
            context.setDurableExecutionContext(
                    new RunnerContextImpl.DurableExecutionContext(
                            "test-key",
                            1L,
                            mock(Action.class),
                            mock(Event.class),
                            state,
                            (key, sequence, action, event, saved) -> {
                                if (!saved.getCallResults().get(0).isPending()) {
                                    // DurableExecutionManager marks store failures at this
                                    // boundary.
                                    throw UncapturableException.wrap(
                                            new IOException("terminal persistence failed"));
                                }
                            }));
            var future =
                    context.durableExecuteAsync(
                            "prepared",
                            String.class,
                            () -> {
                                if (preparationFails) {
                                    throw new IllegalStateException("preparation failed");
                                }
                                return new TestDurableCallable<>(
                                        "prepared", String.class, () -> "ok");
                            });
            assertThrows(UncapturableException.class, future::await);
            assertFalse(((AsyncFutureImpl<?>) future).isDone());
        }
    }

    @Test
    void testDurableExecuteAsyncLegacyCall() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        executor.setBeforeSubmit(
                () -> {
                    assertTrue(
                            context.getDurableExecutionContext()
                                    .getActionState()
                                    .getCallResults()
                                    .get(0)
                                    .isPending());
                    assertEquals(1, context.getCurrentCallIndex());
                });
        TestDurableCallable<String> callable =
                new TestDurableCallable<>("legacy-async", String.class, () -> "ok");

        String result = context.durableExecuteAsync(callable).await();

        assertEquals("ok", result);
        assertEquals(1, callable.getCallCount());
        assertEquals(2, persistCallCount.get());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
        assertSame(context.getDurableExecutionContext().getActionState(), lastPersistedState);
    }

    @Test
    void testDurableExecuteAsyncReconcilableSuccessCall() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        executor.setBeforeSubmit(
                () -> {
                    CallResult current =
                            context.getDurableExecutionContext()
                                    .getActionState()
                                    .getCallResults()
                                    .get(0);
                    assertNotNull(current);
                    assertTrue(current.isPending());
                    assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
                    assertEquals(1, persistCallCount.get());
                });
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-async",
                        String.class,
                        () -> "ok",
                        () -> fail("reconcile should not be called on initial async execution"));

        String result = context.durableExecuteAsync(callable).await();

        assertEquals("ok", result);
        assertEquals(1, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(2, persistCallCount.get());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
    }

    @Test
    void testDurableExecuteAsyncReconcilableReplaySuccess() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(
                new CallResult("recon-async", OBJECT_MAPPER.writeValueAsBytes("cached")));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-async",
                        String.class,
                        () -> fail("call should not be executed"),
                        () -> fail("reconcile should not be called for terminal slot"));

        String result = context.durableExecuteAsync(callable).await();

        assertEquals("cached", result);
        assertEquals(0, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(0, persistCallCount.get());
    }

    @Test
    void testDurableExecuteAsyncReconcilableReplayNullSuccess() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(new CallResult("recon-async", null, null));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestReconcilableCallable<Void> callable =
                new TestReconcilableCallable<>(
                        "recon-async",
                        Void.class,
                        () -> fail("call should not be executed"),
                        () -> fail("reconcile should not be called for terminal slot"));

        assertNull(context.durableExecuteAsync(callable).await());
        assertEquals(0, callable.getCallCount());
        assertEquals(0, callable.getReconcileCount());
        assertEquals(0, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getActionState().getCallResultCount());
    }

    @Test
    void testDurableExecuteAsyncReconcilableReconcileSuccess() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("recon-async"));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-async",
                        String.class,
                        () -> fail("call should not be executed"),
                        () -> "recovered");

        String result = context.durableExecuteAsync(callable).await();

        assertEquals("recovered", result);
        assertEquals(0, callable.getCallCount());
        assertEquals(1, callable.getReconcileCount());
        assertEquals(1, persistCallCount.get());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
    }

    @Test
    void testDurableExecuteAsyncReconcilableReconcileExceptionPersistsFailure() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("recon-async"));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        executor.setBeforeSubmit(
                () -> {
                    CallResult current =
                            context.getDurableExecutionContext()
                                    .getActionState()
                                    .getCallResults()
                                    .get(0);
                    assertNotNull(current);
                    assertTrue(current.isPending());
                    assertEquals(0, persistCallCount.get());
                });
        IllegalArgumentException failure = new IllegalArgumentException("reconcile unavailable");
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "recon-async",
                        String.class,
                        () -> fail("call should not be executed"),
                        () -> {
                            throw failure;
                        });

        IllegalArgumentException thrown =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> context.durableExecuteAsync(callable).await());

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
    void testDurableExecuteAsyncCompletionOnlyReExecutesPendingSlot() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("tool-call"));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>("tool-call", String.class, () -> "recovered");

        String result = context.durableExecuteAsync(callable).await();

        assertEquals("recovered", result);
        assertEquals(1, callable.getCallCount());
        assertEquals(1, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
        CallResult persisted =
                context.getDurableExecutionContext().getActionState().getCallResults().get(0);
        assertTrue(persisted.isSuccess());
    }

    @Test
    void testDurableExecuteAsyncCreatesDeferredReusableHandle() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>("deferred", String.class, () -> "value");

        DurableFuture<String> future = context.durableExecuteAsync(callable);

        assertEquals(0, callable.getCallCount());
        assertEquals(0, persistCallCount.get());
        assertTrue(
                context.getDurableExecutionContext().getActionState().getCallResults().isEmpty());

        assertEquals("value", future.await());
        assertEquals("value", future.await());
        assertEquals(1, callable.getCallCount());
        assertEquals(2, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testGatherReservesBatchBeforeExecutionAndCompletesChildren() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        executor.setBeforeSubmit(
                () -> {
                    List<CallResult> slots =
                            context.getDurableExecutionContext().getActionState().getCallResults();
                    assertEquals(2, slots.size());
                    assertTrue(slots.get(0).isPending());
                    assertTrue(slots.get(1).isPending());
                    assertEquals(2, persistCallCount.get());
                });
        TestDurableCallable<String> first =
                new TestDurableCallable<>("gather-1", String.class, () -> "one");
        TestDurableCallable<String> second =
                new TestDurableCallable<>("gather-2", String.class, () -> "two");

        DurableFuture<String> firstFuture = context.durableExecuteAsync(first);
        DurableFuture<String> secondFuture = context.durableExecuteAsync(second);
        AsyncFuture<List<Outcome<String>>> gathered =
                context.gather(List.of(firstFuture, secondFuture));

        assertEquals(0, persistCallCount.get());
        assertEquals(0, first.getCallCount());
        assertEquals(0, second.getCallCount());
        List<Outcome<String>> outcomes = gathered.await();

        assertEquals("one", outcomes.get(0).getValue());
        assertEquals("two", outcomes.get(1).getValue());
        assertEquals("one", firstFuture.await());
        assertEquals("two", secondFuture.await());
        assertEquals(1, first.getCallCount());
        assertEquals(1, second.getCallCount());
        assertEquals(4, persistCallCount.get());
        assertEquals(2, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testGatherRejectsDuplicateFuture() {
        JavaRunnerContextImpl context =
                createContext(new ActionState(null), new InspectingContinuationActionExecutor());
        DurableFuture<String> future =
                context.durableExecuteAsync(
                        new TestDurableCallable<>("duplicate", String.class, () -> "value"));

        assertThrows(IllegalArgumentException.class, () -> context.gather(List.of(future, future)));
    }

    @Test
    void testGatherRejectsFutureFromAnotherContext() {
        JavaRunnerContextImpl owner =
                createContext(new ActionState(null), new InspectingContinuationActionExecutor());
        JavaRunnerContextImpl other =
                createContext(new ActionState(null), new InspectingContinuationActionExecutor());
        DurableFuture<String> future =
                owner.durableExecuteAsync(
                        new TestDurableCallable<>("foreign", String.class, () -> "value"));

        assertThrows(IllegalArgumentException.class, () -> other.gather(List.of(future)));
    }

    @Test
    void testGatherRejectsCustomFuture() {
        JavaRunnerContextImpl context =
                createContext(new ActionState(null), new InspectingContinuationActionExecutor());
        DurableFuture<String> future = () -> "value";

        assertThrows(IllegalArgumentException.class, () -> context.gather(List.of(future)));
    }

    @Test
    void testGatherReusesFutureResolvedBeforeComposition() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>("resolved", String.class, () -> "value");
        DurableFuture<String> future = context.durableExecuteAsync(callable);
        assertEquals("value", future.await());
        int persistCountAfterChild = persistCallCount.get();

        List<Outcome<String>> outcomes = context.gather(List.of(future)).await();

        assertEquals("value", outcomes.get(0).getValue());
        assertEquals(1, callable.getCallCount());
        assertEquals(persistCountAfterChild, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testGatherReusesFutureResolvedAfterComposition() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        TestDurableCallable<String> first =
                new TestDurableCallable<>("resolved", String.class, () -> "one");
        TestDurableCallable<String> second =
                new TestDurableCallable<>("unresolved", String.class, () -> "two");
        DurableFuture<String> firstFuture = context.durableExecuteAsync(first);
        DurableFuture<String> secondFuture = context.durableExecuteAsync(second);
        AsyncFuture<List<Outcome<String>>> gathered =
                context.gather(List.of(firstFuture, secondFuture));

        assertEquals("one", firstFuture.await());
        List<Outcome<String>> outcomes = gathered.await();

        assertEquals("one", outcomes.get(0).getValue());
        assertEquals("two", outcomes.get(1).getValue());
        assertEquals(1, first.getCallCount());
        assertEquals(1, second.getCallCount());
        assertEquals(2, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testGatherReusesResolvedFailureAsOutcome() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        IllegalStateException failure = new IllegalStateException("failed");
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "resolved-failure",
                        String.class,
                        () -> {
                            throw failure;
                        });
        DurableFuture<String> future = context.durableExecuteAsync(callable);
        assertSame(failure, assertThrows(IllegalStateException.class, future::await));
        int persistCountAfterChild = persistCallCount.get();

        List<Outcome<String>> outcomes = context.gather(List.of(future)).await();

        assertSame(failure, outcomes.get(0).getError());
        assertEquals(1, callable.getCallCount());
        assertEquals(persistCountAfterChild, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testGatherRetriesFutureAfterInterruptedResolution() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        AtomicInteger attempts = new AtomicInteger();
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "interrupted-then-success",
                        String.class,
                        () -> {
                            if (attempts.getAndIncrement() == 0) {
                                throw new InterruptedException("cancelled");
                            }
                            return "value";
                        });
        DurableFuture<String> future = context.durableExecuteAsync(callable);
        Thread.interrupted(); // clear any stray interrupt flag left over from another test

        InterruptedException thrown = assertThrows(InterruptedException.class, future::await);
        assertEquals("cancelled", thrown.getMessage());
        assertTrue(Thread.interrupted(), "the interrupted resolution must restore the flag");
        assertEquals(1, context.getDurableExecutionContext().getActionState().getCallResultCount());
        assertTrue(
                context.getDurableExecutionContext()
                        .getActionState()
                        .getCallResults()
                        .get(0)
                        .isPending(),
                "an interrupted resolution must leave its reserved slot pending");

        List<Outcome<String>> outcomes = context.gather(List.of(future)).await();

        assertEquals("value", outcomes.get(0).getValue());
        assertEquals(2, callable.getCallCount());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testGatherInitialBatchPersistsOutcomes() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        TestDurableCallable<String> first =
                new TestDurableCallable<>("batch-1", String.class, () -> "one");
        TestDurableCallable<String> second =
                new TestDurableCallable<>("batch-2", String.class, () -> "two");

        List<Outcome<String>> outcomes = gather(context, List.of(first, second));

        assertEquals("one", outcomes.get(0).getValue());
        assertEquals("two", outcomes.get(1).getValue());
        assertEquals(1, first.getCallCount());
        assertEquals(1, second.getCallCount());
        assertEquals(4, persistCallCount.get());
        assertEquals(2, context.getDurableExecutionContext().getCurrentCallIndex());
        List<CallResult> persisted =
                context.getDurableExecutionContext().getActionState().getCallResults();
        assertEquals(2, persisted.size());
        assertEquals("batch-1", persisted.get(0).getFunctionId());
        assertTrue(persisted.get(0).isSuccess());
        assertEquals("batch-2", persisted.get(1).getFunctionId());
        assertTrue(persisted.get(1).isSuccess());
    }

    @Test
    void testGatherReconcilesPendingSlot() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(CallResult.pending("batch-1"));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestReconcilableCallable<String> callable =
                new TestReconcilableCallable<>(
                        "batch-1",
                        String.class,
                        () -> fail("call should not be executed"),
                        () -> "recovered");

        List<Outcome<String>> outcomes = gather(context, List.of(callable));

        assertEquals("recovered", outcomes.get(0).getValue());
        assertEquals(0, callable.getCallCount());
        assertEquals(1, callable.getReconcileCount());
        assertEquals(1, persistCallCount.get());
        assertTrue(actionState.getCallResults().get(0).isSuccess());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testGatherRecoversPartialFinalizedBatch() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(
                new CallResult("batch-1", OBJECT_MAPPER.writeValueAsBytes("cached-one")));
        actionState.addCallResult(
                new CallResult("batch-2", OBJECT_MAPPER.writeValueAsBytes("cached-two")));
        actionState.addCallResult(CallResult.pending("batch-3"));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestDurableCallable<String> first =
                new TestDurableCallable<>(
                        "batch-1", String.class, () -> fail("cached slot should not execute"));
        TestDurableCallable<String> second =
                new TestDurableCallable<>(
                        "batch-2", String.class, () -> fail("cached slot should not execute"));
        TestDurableCallable<String> third =
                new TestDurableCallable<>("batch-3", String.class, () -> "fresh-three");

        List<Outcome<String>> outcomes = gather(context, List.of(first, second, third));

        assertEquals("cached-one", outcomes.get(0).getValue());
        assertEquals("cached-two", outcomes.get(1).getValue());
        assertEquals("fresh-three", outcomes.get(2).getValue());
        assertEquals(0, first.getCallCount());
        assertEquals(0, second.getCallCount());
        assertEquals(1, third.getCallCount());
        assertEquals("batch-3", actionState.getCallResults().get(2).getFunctionId());
        assertTrue(actionState.getCallResults().get(2).isSuccess());
        assertEquals(1, persistCallCount.get());
        assertEquals(3, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testGatherReturnsCachedFailureOutcome() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(
                new CallResult(
                        "batch-1",
                        null,
                        OBJECT_MAPPER.writeValueAsBytes(
                                RunnerContextImpl.DurableExecutionException.fromException(
                                        new IllegalStateException("cached failure")))));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "batch-1", String.class, () -> fail("cached slot should not execute"));

        List<Outcome<String>> outcomes = gather(context, List.of(callable));

        assertTrue(outcomes.get(0).isFailure());
        assertInstanceOf(IllegalStateException.class, outcomes.get(0).getError());
        assertTrue(outcomes.get(0).getError().getMessage().contains("cached failure"));
        assertEquals(0, callable.getCallCount());
        assertEquals(0, persistCallCount.get());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testDurableExecuteAsyncStructuredFailureReplaysWithItsTypeAndFields() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "task-async",
                        String.class,
                        () -> {
                            throw new TaskFailure("task-1", "timed out");
                        });
        assertThrows(TaskFailure.class, () -> context.durableExecuteAsync(callable).await());

        ActionState restored =
                org.apache.flink.agents.runtime.actionstate.ActionStateSerde.deserialize(
                        org.apache.flink.agents.runtime.actionstate.ActionStateSerde.serialize(
                                lastPersistedState));
        InspectingContinuationActionExecutor replayExecutor =
                new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl replay = createContext(restored, replayExecutor);
        TaskFailure replayed =
                assertThrows(TaskFailure.class, () -> replay.durableExecuteAsync(callable).await());

        assertEquals("task-1", replayed.getTaskId());
        assertEquals("timed out", replayed.getMessage());
        assertEquals(1, callable.getCallCount());
        assertEquals(0, replayExecutor.getSubmittedCallCount());
    }

    @Test
    void testGatherReturnsStructuredCachedFailureOutcome() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(
                new CallResult(
                        "batch-1",
                        null,
                        OBJECT_MAPPER.writeValueAsBytes(
                                RunnerContextImpl.DurableExecutionException.fromException(
                                        new TaskFailure("task-1", "timed out")))));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "batch-1", String.class, () -> fail("cached slot should not execute"));

        List<Outcome<String>> outcomes = gather(context, List.of(callable));

        TaskFailure replayed = assertInstanceOf(TaskFailure.class, outcomes.get(0).getError());
        assertEquals("task-1", replayed.getTaskId());
        assertEquals(0, callable.getCallCount());
        assertEquals(0, executor.getSubmittedCallCount());
    }

    @Test
    void testGatherReturnsDeserializeFailureAsOutcome() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        ActionState actionState = new ActionState(null);
        actionState.addCallResult(
                new CallResult("batch-1", "not-valid-json".getBytes(StandardCharsets.UTF_8), null));
        JavaRunnerContextImpl context = createContext(actionState, executor);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>(
                        "batch-1", String.class, () -> fail("cached slot should not execute"));

        List<Outcome<String>> outcomes = gather(context, List.of(callable));

        assertTrue(outcomes.get(0).isFailure());
        assertInstanceOf(JsonProcessingException.class, outcomes.get(0).getError());
        assertEquals(0, callable.getCallCount());
        assertEquals(1, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void singleAwaitDoesNotApplyBatchTimeout() throws Exception {
        try (InspectingContinuationActionExecutor executor =
                new InspectingContinuationActionExecutor()) {
            executor.setUseTimeoutCollection(true);
            JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
            ((Configuration) context.getConfig())
                    .set(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT, Duration.ofMillis(1));
            TestDurableCallable<String> callable =
                    new TestDurableCallable<>(
                            "slow-single",
                            String.class,
                            () -> {
                                Thread.sleep(50);
                                return "done";
                            });
            DurableFuture<String> future = context.durableExecuteAsync(callable);
            assertEquals("done", future.await());
            assertEquals("done", future.await());
            assertEquals(1, callable.getCallCount());
            assertTrue(
                    context.getDurableExecutionContext()
                            .getActionState()
                            .getCallResults()
                            .get(0)
                            .isSuccess());
        }
    }

    @Test
    void testGatherPassesParallelismFromConfig() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        ((Configuration) context.getConfig()).set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4);
        TestDurableCallable<String> callable =
                new TestDurableCallable<>("batch-1", String.class, () -> "ok");

        List<Outcome<String>> outcomes = gather(context, List.of(callable));

        assertEquals("ok", outcomes.get(0).getValue());
        assertEquals(1, callable.getCallCount());
        executor.close();
    }

    @Test
    void testGatherTimeoutKeepsCompletedOutcomes() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        // Keep unfinished calls blocked even if the scheduler resumes after the deadline.
        try (InspectingContinuationActionExecutor executor =
                new InspectingContinuationActionExecutor()) {
            executor.setUseTimeoutCollection(true);
            JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
            ((Configuration) context.getConfig())
                    .set(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT, Duration.ofSeconds(1));
            TestDurableCallable<String> first =
                    new TestDurableCallable<>("batch-1", String.class, () -> "fast");
            TestDurableCallable<String> second =
                    new TestDurableCallable<>(
                            "batch-2",
                            String.class,
                            () -> {
                                started.countDown();
                                release.await();
                                return "slow";
                            });

            var completed = context.durableExecuteAsync(first);
            assertEquals("fast", completed.await());
            var batch =
                    startCalls(context, List.of(completed, context.durableExecuteAsync(second)), 2);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            List<Outcome<String>> outcomes = context.gather(batch).await();

            assertEquals("fast", outcomes.get(0).getValue());
            assertTrue(outcomes.get(1).isFailure());
            assertInstanceOf(TimeoutException.class, outcomes.get(1).getError());

            assertEquals(1, first.getCallCount());
            assertEquals(1, second.getCallCount());
            List<CallResult> persisted =
                    context.getDurableExecutionContext().getActionState().getCallResults();
            assertTrue(persisted.get(0).isSuccess());
            assertTrue(persisted.get(1).isFailure());
            assertEquals(2, context.getDurableExecutionContext().getCurrentCallIndex());
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitCompletionExceptionPreservesBusinessFailure(boolean gathered) throws Exception {
        for (boolean durable : List.of(false, true)) {
            ActionState state = new ActionState(null);
            JavaRunnerContextImpl context = createContext(state, null);
            CompletionException failure = new CompletionException(new AssertionError("cause"));
            TestDurableCallable<String> callable =
                    new TestDurableCallable<>(
                            "wrapped-error",
                            String.class,
                            () -> {
                                throw failure;
                            });
            AsyncFuture<String> future =
                    durable
                            ? context.durableExecuteAsync(callable)
                            : context.executeAsync(callable::call);
            if (gathered) {
                assertSame(failure, context.gather(List.of(future)).await().get(0).getError());
            } else {
                assertSame(failure, assertThrows(CompletionException.class, future::await));
            }
            assertEquals(1, callable.getCallCount());
            if (durable) {
                assertTrue(state.getCallResults().get(0).isFailure());
            } else {
                assertEquals(0, state.getCallResultCount());
            }
        }
    }

    @Test
    void testGatherTimeoutLeavesUnsubmittedSlotsPending() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        // Keep unfinished calls blocked even if the scheduler resumes after the deadline.
        try (InspectingContinuationActionExecutor executor =
                new InspectingContinuationActionExecutor()) {
            executor.setUseTimeoutCollection(true);
            JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
            ((Configuration) context.getConfig())
                    .set(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT, Duration.ofSeconds(1));
            ((Configuration) context.getConfig())
                    .set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 2);
            TestDurableCallable<String> first =
                    new TestDurableCallable<>(
                            "batch-1",
                            String.class,
                            () -> {
                                started.countDown();
                                release.await();
                                return "one";
                            });
            TestDurableCallable<String> second =
                    new TestDurableCallable<>(
                            "batch-2",
                            String.class,
                            () -> {
                                started.countDown();
                                release.await();
                                return "two";
                            });
            TestDurableCallable<String> third =
                    new TestDurableCallable<>("batch-3", String.class, () -> "three");
            TestDurableCallable<String> fourth =
                    new TestDurableCallable<>("batch-4", String.class, () -> "four");

            var batch =
                    startCalls(
                            context,
                            List.of(first, second, third, fourth).stream()
                                    .map(context::durableExecuteAsync)
                                    .collect(Collectors.toList()),
                            2);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            List<Outcome<String>> outcomes = context.gather(batch).await();

            assertTrue(outcomes.get(0).isFailure());
            assertTrue(outcomes.get(1).isFailure());
            assertTrue(outcomes.get(2).isFailure());
            assertTrue(outcomes.get(3).isFailure());
            List<CallResult> persisted =
                    context.getDurableExecutionContext().getActionState().getCallResults();
            assertTrue(persisted.get(0).isFailure());
            assertTrue(persisted.get(1).isFailure());
            assertTrue(persisted.get(2).isPending());
            assertTrue(persisted.get(3).isPending());
            assertEquals(4, context.getDurableExecutionContext().getCurrentCallIndex());
        } finally {
            release.countDown();
        }
    }

    @Test
    void testGatherTimeoutLeavesQueuedButUnstartedSlotsPending() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        executor.setUseTimeoutCollection(true);
        // Pool has fewer threads than the parallelism budget, so two suppliers are handed to a
        // saturated pool and sit in its queue without ever running before the deadline.
        executor.setBatchThreads(2);
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        ((Configuration) context.getConfig())
                .set(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT, Duration.ofSeconds(1));
        ((Configuration) context.getConfig()).set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        Callable<String> slow =
                () -> {
                    started.countDown();
                    release.await();
                    return "slow";
                };
        TestDurableCallable<String> first =
                new TestDurableCallable<>("batch-1", String.class, slow);
        TestDurableCallable<String> second =
                new TestDurableCallable<>("batch-2", String.class, slow);
        TestDurableCallable<String> third =
                new TestDurableCallable<>("batch-3", String.class, slow);
        TestDurableCallable<String> fourth =
                new TestDurableCallable<>("batch-4", String.class, slow);

        try {
            var batch =
                    startCalls(
                            context,
                            List.of(first, second, third, fourth).stream()
                                    .map(context::durableExecuteAsync)
                                    .collect(Collectors.toList()),
                            4);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            List<Outcome<String>> outcomes = context.gather(batch).await();

            assertTrue(outcomes.get(0).isFailure());
            assertTrue(outcomes.get(1).isFailure());
            assertTrue(outcomes.get(2).isFailure());
            assertTrue(outcomes.get(3).isFailure());
            // Only the two workers that actually began executing count as started, so exactly two
            // suppliers were invoked while the queued pair never ran.
            int totalCalls =
                    first.getCallCount()
                            + second.getCallCount()
                            + third.getCallCount()
                            + fourth.getCallCount();
            assertEquals(2, totalCalls);
            // The queued-but-unstarted slots were cancelled, so even after the two running
            // workers finish and free their pool threads, the queued tool bodies never execute.
            release.countDown();
            executor.batchExecutor.shutdown();
            assertTrue(executor.batchExecutor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(
                    2,
                    first.getCallCount()
                            + second.getCallCount()
                            + third.getCallCount()
                            + fourth.getCallCount());
            List<CallResult> persisted =
                    context.getDurableExecutionContext().getActionState().getCallResults();
            // Started slots are persisted as timeout failures. Queued slots remain pending so
            // recovery re-executes them instead of replaying a false failure.
            long failed = persisted.stream().filter(CallResult::isFailure).count();
            long pending = persisted.stream().filter(CallResult::isPending).count();
            assertEquals(2, failed);
            assertEquals(2, pending);
            assertEquals(4, context.getDurableExecutionContext().getCurrentCallIndex());
        } finally {
            release.countDown();
            executor.close();
        }
    }

    @Test
    void testGatherInterruptionLeavesRemainingSlotsPendingAndPropagates() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        TestDurableCallable<String> first =
                new TestDurableCallable<>("batch-1", String.class, () -> "one");
        TestDurableCallable<String> second =
                new TestDurableCallable<>(
                        "batch-2",
                        String.class,
                        () -> {
                            throw new InterruptedException("cancelled");
                        });
        TestDurableCallable<String> third =
                new TestDurableCallable<>("batch-3", String.class, () -> "three");
        Thread.interrupted(); // clear any stray interrupt flag left over from another test

        InterruptedException thrown =
                assertThrows(
                        InterruptedException.class,
                        () -> gather(context, List.of(first, second, third)));

        assertEquals("cancelled", thrown.getMessage());
        assertTrue(
                Thread.interrupted(),
                "the calling thread's interrupt flag must be restored, not swallowed");
        List<CallResult> persisted =
                context.getDurableExecutionContext().getActionState().getCallResults();
        assertEquals("batch-1", persisted.get(0).getFunctionId());
        assertTrue(
                persisted.get(0).isSuccess(),
                "the slot finalized before the interruption was observed must keep its outcome");
        assertTrue(
                persisted.get(1).isPending(),
                "the interrupted slot must not be persisted as a durable tool failure");
        assertTrue(
                persisted.get(2).isPending(),
                "slots after the interrupted one must stay pending, not be finalized");
        assertEquals(
                3,
                context.getDurableExecutionContext().getCurrentCallIndex(),
                "each future owns its reserved slot; a restored action starts its cursor at zero");
    }

    @Test
    void testMixedGatherOrdinaryInterruptionKeepsEarlierDurableOutcomes() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        AtomicInteger chargeCalls = new AtomicInteger();
        AtomicInteger ordinaryCalls = new AtomicInteger();
        InterruptedException interruption = new InterruptedException("cancelled");
        TestDurableCallable<String> charge =
                new TestDurableCallable<>(
                        "charge",
                        String.class,
                        () -> {
                            chargeCalls.incrementAndGet();
                            return "charged";
                        });
        TestDurableCallable<String> later =
                new TestDurableCallable<>("later", String.class, () -> "later");
        AsyncFuture<String> ordinary =
                context.executeAsync(
                        () -> {
                            if (ordinaryCalls.incrementAndGet() == 1) {
                                throw interruption;
                            }
                            return "retried";
                        });
        AsyncFuture<List<Outcome<String>>> gathered =
                context.gather(
                        List.of(
                                context.durableExecuteAsync(charge),
                                ordinary,
                                context.durableExecuteAsync(later)));
        Thread.interrupted(); // clear any stray interrupt flag left over from another test

        assertSame(interruption, assertThrows(InterruptedException.class, gathered::await));

        assertTrue(Thread.interrupted());
        List<CallResult> persisted =
                context.getDurableExecutionContext().getActionState().getCallResults();
        assertTrue(persisted.get(0).isSuccess());
        assertTrue(persisted.get(1).isPending());
        assertEquals(2, context.getDurableExecutionContext().getCurrentCallIndex());

        List<Outcome<String>> outcomes = gathered.await();

        assertEquals("charged", outcomes.get(0).getValue());
        assertEquals("retried", outcomes.get(1).getValue());
        assertEquals("later", outcomes.get(2).getValue());
        assertEquals(1, chargeCalls.get());
        assertEquals(2, ordinaryCalls.get());
        assertEquals(2, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void frameworkFaultInDurableBatchLeavesItsSlotPending() throws Exception {
        ActionState state = new ActionState(null);
        JavaRunnerContextImpl context = createContext(state, null);
        UncapturableException fault =
                UncapturableException.wrap(new IOException("framework unavailable"));
        TestDurableCallable<String> failed =
                new TestDurableCallable<>(
                        "failed",
                        String.class,
                        () -> {
                            throw fault;
                        });
        List<DurableCallable<String>> calls =
                List.of(
                        new TestDurableCallable<>("before", String.class, () -> "before"),
                        failed,
                        new TestDurableCallable<>("after", String.class, () -> "after"));

        assertSame(fault, assertThrows(UncapturableException.class, () -> gather(context, calls)));

        assertEquals(3, context.getCurrentCallIndex());
        assertEquals(3, state.getCallResultCount());
        assertTrue(state.getCallResults().get(0).isSuccess());
        assertTrue(state.getCallResults().subList(1, 3).stream().allMatch(CallResult::isPending));
    }

    @Test
    void testGatherWithoutDurableStateInterruptionPropagates() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context =
                new JavaRunnerContextImpl(
                        metricGroup,
                        () -> {},
                        new AgentPlan(new HashMap<>(), new HashMap<>()),
                        null,
                        "test-job",
                        executor,
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        context.setContinuationContext(new ContinuationContext());
        TestDurableCallable<String> first =
                new TestDurableCallable<>("batch-1", String.class, () -> "one");
        TestDurableCallable<String> second =
                new TestDurableCallable<>(
                        "batch-2",
                        String.class,
                        () -> {
                            throw new InterruptedException("cancelled");
                        });
        Thread.interrupted(); // clear any stray interrupt flag left over from another test

        InterruptedException thrown =
                assertThrows(
                        InterruptedException.class, () -> gather(context, List.of(first, second)));

        assertEquals("cancelled", thrown.getMessage());
        assertTrue(
                Thread.interrupted(),
                "the calling thread's interrupt flag must be restored, not swallowed, even"
                        + " without a durable store to persist pending slots into");
    }

    @Test
    void testGatherFinalizeFailureReturnsOutcomeAndKeepsSlotPending() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        FailingSerializeOnValueContext context =
                new FailingSerializeOnValueContext(
                        metricGroup,
                        () -> {},
                        new AgentPlan(new HashMap<>(), new HashMap<>()),
                        null,
                        "test-job",
                        executor,
                        "two");
        context.setContinuationContext(new ContinuationContext());
        ActionStatePersister persister =
                (key, sequenceNumber, action, event, state) -> {
                    persistCallCount.incrementAndGet();
                    lastPersistedState = state;
                };
        context.setDurableExecutionContext(
                new RunnerContextImpl.DurableExecutionContext(
                        "test-key",
                        1L,
                        mock(Action.class),
                        mock(Event.class),
                        new ActionState(null),
                        persister));
        TestDurableCallable<String> first =
                new TestDurableCallable<>("batch-1", String.class, () -> "one");
        TestDurableCallable<String> second =
                new TestDurableCallable<>("batch-2", String.class, () -> "two");

        List<Outcome<String>> outcomes = gather(context, List.of(first, second));

        assertEquals("one", outcomes.get(0).getValue());
        assertTrue(outcomes.get(1).isFailure());
        assertTrue(outcomes.get(1).getError().getMessage().contains("serialize failed"));
        List<CallResult> persisted =
                context.getDurableExecutionContext().getActionState().getCallResults();
        assertTrue(persisted.get(0).isSuccess());
        assertTrue(persisted.get(1).isPending());
        assertEquals(2, context.getDurableExecutionContext().getCurrentCallIndex());
    }

    @Test
    void testOrdinaryAsyncIsDeferredAndDoesNotSerializeOrPersist() throws Exception {
        InspectingContinuationActionExecutor executor = new InspectingContinuationActionExecutor();
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        AtomicInteger calls = new AtomicInteger();
        Object value = new Object();
        AsyncFuture<Object> future =
                context.executeAsync(
                        () -> {
                            calls.incrementAndGet();
                            return value;
                        });
        assertFalse(future instanceof DurableFuture);
        assertEquals(0, calls.get());
        assertSame(value, future.await());
        assertSame(value, future.await());
        assertSame(value, context.gather(List.of(future)).await().get(0).getValue());
        assertEquals(1, calls.get());
        assertEquals(0, context.getCurrentCallIndex());
        assertTrue(
                context.getDurableExecutionContext().getActionState().getCallResults().isEmpty());
        assertEquals(0, persistCallCount.get());
    }

    @Test
    void testOrdinaryBatchPreservesOrderAndCachesFailuresWithoutDurableState() throws Exception {
        JavaRunnerContextImpl context = createContext(new ActionState(null), null);
        AtomicInteger calls = new AtomicInteger();
        Exception failure = new Exception("ordinary failure");
        AsyncFuture<String> failed =
                context.executeAsync(
                        () -> {
                            calls.incrementAndGet();
                            throw failure;
                        });
        AsyncFuture<String> successful = context.executeAsync(() -> "ok");
        AsyncFuture<List<Outcome<String>>> batch = context.gather(List.of(failed, successful));
        assertEquals(0, calls.get());
        List<Outcome<String>> outcomes = batch.await();
        assertSame(failure, outcomes.get(0).getError());
        assertEquals("ok", outcomes.get(1).getValue());
        assertSame(outcomes, batch.await());
        assertSame(failure, assertThrows(Exception.class, failed::await));
        assertEquals(1, calls.get());
        assertEquals(0, persistCallCount.get());
        assertEquals(0, context.getCurrentCallIndex());
    }

    @Test
    void testMixedBatchRecoveryOnlyReexecutesOrdinaryCalls() throws Exception {
        ActionState state = new ActionState(null);
        AtomicInteger ordinaryCalls = new AtomicInteger();
        TestDurableCallable<String> before =
                new TestDurableCallable<>("before", String.class, () -> "before");
        TestDurableCallable<String> durable =
                new TestDurableCallable<>("durable", String.class, () -> "durable");
        TestDurableCallable<String> after =
                new TestDurableCallable<>("after", String.class, () -> "after");
        for (int attempt = 1; attempt <= 2; attempt++) {
            InspectingContinuationActionExecutor executor =
                    new InspectingContinuationActionExecutor();
            JavaRunnerContextImpl context = createContext(state, executor);
            assertEquals("before", context.durableExecute(before));
            executor.setBeforeSubmit(
                    () -> {
                        assertEquals("durable", state.getCallResults().get(1).getFunctionId());
                        assertEquals(2, context.getCurrentCallIndex());
                    });
            AsyncFuture<String> ordinary =
                    context.executeAsync(() -> "ordinary-" + ordinaryCalls.incrementAndGet());
            DurableFuture<String> persistent = context.durableExecuteAsync(durable);
            assertInstanceOf(AsyncFuture.class, persistent);
            List<Outcome<String>> outcomes = context.gather(List.of(ordinary, persistent)).await();
            assertEquals("ordinary-" + attempt, outcomes.get(0).getValue());
            assertEquals("durable", outcomes.get(1).getValue());
            assertEquals("after", context.durableExecute(after));
            assertEquals(3, context.getCurrentCallIndex());
            assertEquals(3, state.getCallResults().size());
        }
        assertEquals(2, ordinaryCalls.get());
        assertEquals(1, before.getCallCount());
        assertEquals(1, durable.getCallCount());
        assertEquals(1, after.getCallCount());
    }

    @Test
    void testMixedBatchMapsCachedResultPendingReconcilerAndFailureToDurableSlots()
            throws Exception {
        ActionState state = new ActionState(null);
        state.addCallResult(new CallResult("cached", OBJECT_MAPPER.writeValueAsBytes("cached")));
        state.addCallResult(CallResult.pending("pending"));
        JavaRunnerContextImpl context = createContext(state, null);
        TestDurableCallable<String> cached =
                new TestDurableCallable<>("cached", String.class, () -> fail("must replay"));
        TestReconcilableCallable<String> pending =
                new TestReconcilableCallable<>(
                        "pending", String.class, () -> fail("must reconcile"), () -> "reconciled");
        TestDurableCallable<String> failed =
                new TestDurableCallable<>(
                        "failed",
                        String.class,
                        () -> {
                            throw new IllegalStateException("durable failure");
                        });
        List<Outcome<String>> outcomes =
                context.gather(
                                List.of(
                                        context.executeAsync(() -> "ordinary-1"),
                                                context.durableExecuteAsync(cached),
                                        context.executeAsync(() -> "ordinary-2"),
                                                context.durableExecuteAsync(pending),
                                        context.durableExecuteAsync(failed),
                                                context.executeAsync(() -> "ordinary-3")))
                        .await();
        assertEquals(
                List.of("ordinary-1", "cached", "ordinary-2", "reconciled"),
                outcomes.subList(0, 4).stream()
                        .map(Outcome::getValue)
                        .collect(Collectors.toList()));
        assertEquals("durable failure", outcomes.get(4).getError().getMessage());
        assertEquals("ordinary-3", outcomes.get(5).getValue());
        assertEquals(3, state.getCallResults().size());
        assertTrue(state.getCallResults().get(2).isFailure());
        assertEquals(3, context.getCurrentCallIndex());
    }

    @ParameterizedTest
    @MethodSource("cancellationFailures")
    void testOrdinaryInterruptionIsNotCachedInSingleOrGatheredHandles(
            Exception failure, boolean interrupts) throws Exception {
        for (boolean gathered : List.of(false, true)) {
            JavaRunnerContextImpl context = createContext(new ActionState(null), null);
            AtomicInteger calls = new AtomicInteger();
            AsyncFuture<String> future =
                    context.executeAsync(
                            () -> {
                                if (calls.incrementAndGet() == 1) {
                                    throw failure;
                                }
                                return "retried";
                            });
            AsyncFuture<?> handle = gathered ? context.gather(List.of(future)) : future;
            try {
                assertSame(failure, assertThrows(Exception.class, handle::await));
                assertEquals(interrupts, Thread.interrupted());
                handle.await();
                assertEquals("retried", future.await());
                assertEquals(2, calls.get());
                assertEquals(0, context.getCurrentCallIndex());
                assertEquals(0, persistCallCount.get());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void testOrdinaryGatherRejectsInvalidHandlesBeforeExecution() throws Exception {
        JavaRunnerContextImpl context = createContext(new ActionState(null), null);
        JavaRunnerContextImpl other = createContext(new ActionState(null), null);
        AtomicInteger calls = new AtomicInteger();
        AsyncFuture<Integer> future = context.executeAsync(calls::incrementAndGet);
        assertThrows(IllegalArgumentException.class, () -> context.gather(List.of(future, future)));
        assertThrows(IllegalArgumentException.class, () -> other.gather(List.of(future)));
        assertThrows(
                IllegalArgumentException.class,
                () -> context.gather(List.of(context.gather(List.of(future)))));
        AsyncFuture<Integer> foreign = () -> 1;
        assertThrows(IllegalArgumentException.class, () -> context.gather(List.of(foreign)));
        assertTrue(context.gather(List.of()).await().isEmpty());
        assertEquals(0, calls.get());
    }

    @Test
    void realFallbackBatchTimeoutKeepsUnstartedDurableCallsReplayable() throws Exception {
        Assumptions.assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        ContinuationActionExecutor executor = new ContinuationActionExecutor(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger ordinaryCalls = new AtomicInteger();
        ActionState state = new ActionState(null);
        JavaRunnerContextImpl context = createContext(state, executor);
        ((Configuration) context.getConfig())
                .set(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT, Duration.ofMillis(1000));
        ((Configuration) context.getConfig()).set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 2);
        TestDurableCallable<String> first =
                new TestDurableCallable<>(
                        "started",
                        String.class,
                        () -> {
                            started.countDown();
                            release.await();
                            return "late";
                        });
        TestDurableCallable<String> second =
                new TestDurableCallable<>("pending", String.class, () -> "recovered");
        try {
            var batch =
                    startCalls(
                            context,
                            List.of(
                                    context.durableExecuteAsync(first),
                                    context.executeAsync(
                                            () -> {
                                                ordinaryCalls.incrementAndGet();
                                                return "ordinary";
                                            }),
                                    context.durableExecuteAsync(second)),
                            2);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            List<Outcome<String>> outcomes = context.gather(batch).await();
            assertTrue(outcomes.stream().allMatch(Outcome::isFailure));
            assertTrue(state.getCallResults().get(0).isFailure());
            assertTrue(state.getCallResults().get(1).isPending());
            assertEquals(0, ordinaryCalls.get());
            assertEquals(0, second.getCallCount());
            release.countDown();
            // Queue barrier: cancelled calls cannot sneak in after timeout.
            executor.submitAsync(new ContinuationContext(), () -> "drained")
                    .get(5, TimeUnit.SECONDS);
            JavaRunnerContextImpl recovered = createContext(state, executor);
            List<Outcome<String>> replay =
                    recovered
                            .gather(
                                    List.of(
                                            recovered.durableExecuteAsync(first),
                                            recovered.executeAsync(
                                                    () -> {
                                                        ordinaryCalls.incrementAndGet();
                                                        return "ordinary";
                                                    }),
                                            recovered.durableExecuteAsync(second)))
                            .await();
            assertTrue(replay.get(0).isFailure());
            assertEquals("ordinary", replay.get(1).getValue());
            assertEquals("recovered", replay.get(2).getValue());
            assertEquals(1, first.getCallCount());
            assertEquals(1, ordinaryCalls.get());
            assertEquals(1, second.getCallCount());
            assertTrue(state.getCallResults().get(1).isSuccess());
        } finally {
            release.countDown();
            executor.close();
        }
    }

    @Test
    void networkTimeoutRemainsACachedAndPersistedBusinessFailure() throws Exception {
        for (boolean gathered : List.of(false, true)) {
            JavaRunnerContextImpl context = createContext(new ActionState(null), null);
            SocketTimeoutException failure = new SocketTimeoutException("timeout");
            AtomicInteger calls = new AtomicInteger();
            AsyncFuture<String> ordinary =
                    context.executeAsync(
                            () -> {
                                calls.incrementAndGet();
                                throw failure;
                            });
            TestDurableCallable<String> call =
                    new TestDurableCallable<>(
                            "timeout",
                            String.class,
                            () -> {
                                throw failure;
                            });
            AsyncFuture<String> durable = context.durableExecuteAsync(call);
            if (gathered) {
                List<Outcome<String>> outcomes = context.gather(List.of(ordinary, durable)).await();
                assertSame(failure, outcomes.get(0).getError());
                assertSame(failure, outcomes.get(1).getError());
            }
            for (int i = 0; i < 2; i++) {
                assertSame(failure, assertThrows(Exception.class, ordinary::await));
                assertSame(failure, assertThrows(Exception.class, durable::await));
            }
            assertEquals(1, calls.get());
            assertEquals(1, call.getCallCount());
            assertTrue(
                    context.getDurableExecutionContext()
                            .getActionState()
                            .getCallResults()
                            .get(0)
                            .isFailure());
            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    static Stream<Arguments> cancellationFailures() {
        return Stream.of(
                Arguments.of(new InterruptedException(), true),
                Arguments.of(new ClosedByInterruptException(), true),
                Arguments.of(new RuntimeException(new InterruptedException()), true),
                Arguments.of(new RuntimeException(new ClosedByInterruptException()), true),
                Arguments.of(new CancellationException(), false),
                Arguments.of(new RuntimeException(new CancellationException()), false));
    }

    @ParameterizedTest
    @MethodSource("cancellationFailures")
    void cancellationNeverBecomesADurableOutcome(Exception failure, boolean interrupts)
            throws Exception {
        for (String mode : List.of("sync", "async", "pending", "batch", "mixed")) {
            ActionState state = new ActionState(null);
            JavaRunnerContextImpl context = createContext(state, null);
            TestDurableCallable<String> call =
                    new TestDurableCallable<>(
                            "cancelled",
                            String.class,
                            () -> {
                                throw failure;
                            });
            if (mode.equals("pending")) {
                context.reservePendingBatch(List.of(call.getId()));
            }
            try {
                Exception raised =
                        assertThrows(
                                Exception.class,
                                () -> {
                                    switch (mode) {
                                        case "sync":
                                            context.durableExecute(call);
                                            break;
                                        case "async":
                                        case "pending":
                                            context.durableExecuteAsync(call).await();
                                            break;
                                        case "batch":
                                            context.gather(
                                                            List.of(
                                                                    context.durableExecuteAsync(
                                                                            call)))
                                                    .await();
                                            break;
                                        default:
                                            context.gather(
                                                            List.of(
                                                                    context.executeAsync(
                                                                            () -> "ordinary"),
                                                                    context.durableExecuteAsync(
                                                                            call)))
                                                    .await();
                                    }
                                });
                assertSame(failure, raised);
                assertEquals(interrupts, Thread.interrupted());
                assertEquals(mode.equals("sync") ? 0 : 1, context.getCurrentCallIndex());
                assertTrue(state.getCallResults().stream().allMatch(CallResult::isPending));
                assertEquals(mode.equals("sync") ? 0 : 1, state.getCallResultCount());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void slidingWindowMakesProgressPastSlowFirstCallAndPreservesOrder() throws Exception {
        ContinuationActionExecutor executor = new ContinuationActionExecutor(3);
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        CountDownLatch thirdStarted = new CountDownLatch(1);
        CyclicBarrier firstPair = new CyclicBarrier(2);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        try {
            List<Callable<String>> calls =
                    List.of(
                            () -> {
                                peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                                try {
                                    firstPair.await(5, TimeUnit.SECONDS);
                                    assertThat(thirdStarted.await(5, TimeUnit.SECONDS)).isTrue();
                                    return "first";
                                } finally {
                                    inFlight.decrementAndGet();
                                }
                            },
                            () -> {
                                peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                                try {
                                    firstPair.await(5, TimeUnit.SECONDS);
                                    throw new IllegalArgumentException("second failed");
                                } finally {
                                    inFlight.decrementAndGet();
                                }
                            },
                            () -> {
                                peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                                try {
                                    assertThat(AsyncExecutorThreadFactory.isAsyncExecutorThread())
                                            .isTrue();
                                    thirdStarted.countDown();
                                    return "third";
                                } finally {
                                    inFlight.decrementAndGet();
                                }
                            });
            ((Configuration) context.getConfig())
                    .set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 2);
            List<Outcome<String>> result = runGather(context, calls);
            assertThat(peak.get()).isEqualTo(2);
            assertThat(result.get(0).getValue()).isEqualTo("first");
            assertThat(result.get(1).getError()).hasMessage("second failed");
            assertThat(result.get(2).getValue()).isEqualTo("third");
        } finally {
            executor.close();
        }
    }

    @Test
    void parallelismOneSerializesCallsEvenWithMultipleWorkers() throws Exception {
        ContinuationActionExecutor executor = new ContinuationActionExecutor(3);
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        AtomicInteger sequence = new AtomicInteger();
        try {
            ((Configuration) context.getConfig())
                    .set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 1);
            List<Outcome<Integer>> result =
                    runGather(
                            context,
                            List.of(
                                    sequence::incrementAndGet,
                                    sequence::incrementAndGet,
                                    sequence::incrementAndGet));
            assertThat(result).extracting(Outcome::getValue).containsExactly(1, 2, 3);
        } finally {
            executor.close();
        }
    }

    @Test
    void callerInterruptionCancelsRunningAndQueuedCalls() throws Exception {
        Assumptions.assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        ContinuationActionExecutor executor = new ContinuationActionExecutor(1);
        JavaRunnerContextImpl context = createContext(new ActionState(null), executor);
        ((Configuration) context.getConfig()).set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 2);
        ExecutorService driver = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicInteger unwantedCalls = new AtomicInteger();
        try {
            Future<?> batch =
                    driver.submit(
                            () ->
                                    runGather(
                                            context,
                                            List.of(
                                                    () -> {
                                                        started.countDown();
                                                        try {
                                                            new CountDownLatch(1).await();
                                                            return 0;
                                                        } catch (InterruptedException e) {
                                                            interrupted.countDown();
                                                            throw e;
                                                        }
                                                    },
                                                    unwantedCalls::incrementAndGet)));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            batch.cancel(true);
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
            driver.submit(() -> {}).get(5, TimeUnit.SECONDS);
            executor.submitAsync(new ContinuationContext(), () -> "sentinel")
                    .get(5, TimeUnit.SECONDS);
            assertThat(unwantedCalls.get()).isZero();
        } finally {
            driver.shutdownNow();
            executor.close();
        }
    }

    /** Runs the production scheduler on both fallback workers and JDK 21 continuations. */
    private static <T> List<Outcome<T>> runGather(
            JavaRunnerContextImpl context, List<Callable<T>> calls) throws Exception {
        CompletableFuture<List<Outcome<T>>> result = new CompletableFuture<>();
        Runnable action =
                () -> {
                    try {
                        List<AsyncFuture<T>> futures = new ArrayList<>();
                        for (Callable<T> call : calls) {
                            futures.add(context.executeAsync(call));
                        }
                        result.complete(context.gather(futures).await());
                    } catch (Exception | Error failure) {
                        result.completeExceptionally(failure);
                    }
                };
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!context.getContinuationExecutor()
                .executeAction(context.getContinuationContext(), action)) {
            assertTrue(System.nanoTime() < deadline, "Gather did not finish");
            Thread.sleep(1);
        }
        return result.get(5, TimeUnit.SECONDS);
    }

    private JavaRunnerContextImpl createContext(
            ActionState actionState, ContinuationActionExecutor executor) {
        JavaRunnerContextImpl context =
                new JavaRunnerContextImpl(
                        metricGroup,
                        () -> {},
                        new AgentPlan(new HashMap<>(), new HashMap<>()),
                        null,
                        "test-job",
                        executor,
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        context.setContinuationContext(new ContinuationContext());
        ActionStatePersister persister =
                (key, sequenceNumber, action, event, state) -> {
                    persistCallCount.incrementAndGet();
                    lastPersistedState = state;
                };
        context.setDurableExecutionContext(
                new RunnerContextImpl.DurableExecutionContext(
                        "test-key",
                        1L,
                        mock(Action.class),
                        mock(Event.class),
                        actionState,
                        persister));
        return context;
    }

    /** Starts selected calls before the batch deadline, retaining real worker queueing. */
    @SuppressWarnings("unchecked")
    private static <T> List<AsyncFuture<T>> startCalls(
            JavaRunnerContextImpl context, List<? extends AsyncFuture<T>> calls, int submissions)
            throws Exception {
        List<AsyncFuture<T>> batch = new ArrayList<>(calls);
        for (AsyncFuture<T> call : calls) {
            SchedulableFuture<T> source = AsyncFutureImpl.requireSchedulable(call, context);
            source.validate(context);
            source.prepare(context);
        }
        for (int i = 0; i < submissions; i++) {
            SchedulableFuture<T> source = AsyncFutureImpl.requireSchedulable(calls.get(i), context);
            SchedulableFuture<T> wrapper = mock(SchedulableFuture.class, delegatesTo(source));
            doReturn(source.start()).when(wrapper).start();
            batch.set(i, wrapper);
        }
        return batch;
    }

    private static <T> List<Outcome<T>> gather(
            JavaRunnerContextImpl context, List<? extends DurableCallable<T>> callables)
            throws Exception {
        List<DurableFuture<T>> futures = new ArrayList<>(callables.size());
        for (DurableCallable<T> callable : callables) {
            futures.add(context.durableExecuteAsync(callable));
        }
        return context.gather(futures).await();
    }

    private static final class InspectingContinuationActionExecutor
            extends ContinuationActionExecutor implements AutoCloseable {
        private Runnable beforeSubmit;
        private boolean useTimeoutCollection;
        private int submittedCalls;
        private ExecutorService batchExecutor = Executors.newFixedThreadPool(4);

        private InspectingContinuationActionExecutor() {
            super(1, () -> {}, null, null);
        }

        private int getSubmittedCallCount() {
            return submittedCalls;
        }

        @Override
        public <T> CompletableFuture<T> submitAsync(
                ContinuationContext context, Callable<T> callable) {
            if (submittedCalls++ == 0 && beforeSubmit != null) {
                beforeSubmit.run();
            }
            if (useTimeoutCollection) {
                CompletableFuture<T> result = new CompletableFuture<>();
                var task =
                        batchExecutor.submit(
                                () -> {
                                    try {
                                        result.complete(callable.call());
                                    } catch (Throwable e) {
                                        result.completeExceptionally(e);
                                    }
                                });
                result.whenComplete(
                        (value, error) -> {
                            if (result.isCancelled()) {
                                task.cancel(true);
                            }
                        });
                return result;
            }
            CompletableFuture<T> result = new CompletableFuture<>();
            try {
                result.complete(callable.call());
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
            return result;
        }

        @Override
        public <T> T awaitFuture(ContinuationContext context, CompletableFuture<T> future)
                throws Exception {
            try {
                return future.get();
            } catch (ExecutionException error) {
                throw (Exception) error.getCause();
            }
        }

        private void setBeforeSubmit(Runnable beforeSubmit) {
            this.beforeSubmit = beforeSubmit;
        }

        private void setUseTimeoutCollection(boolean useTimeoutCollection) {
            this.useTimeoutCollection = useTimeoutCollection;
        }

        private void setBatchThreads(int threads) {
            batchExecutor.shutdownNow();
            batchExecutor = Executors.newFixedThreadPool(threads);
        }

        @Override
        public void close() {
            batchExecutor.shutdownNow();
            super.close();
        }
    }

    private static final class FailingSerializeOnValueContext extends JavaRunnerContextImpl {
        private final String failOnResult;

        private FailingSerializeOnValueContext(
                FlinkAgentsMetricGroupImpl agentMetricGroup,
                Runnable mailboxThreadChecker,
                AgentPlan agentPlan,
                ResourceCache resourceCache,
                String jobIdentifier,
                ContinuationActionExecutor continuationExecutor,
                String failOnResult) {
            super(
                    agentMetricGroup,
                    mailboxThreadChecker,
                    agentPlan,
                    resourceCache,
                    jobIdentifier,
                    continuationExecutor,
                    TypeInformation.of(Event.class).createSerializer(new SerializerConfigImpl()),
                    false);
            this.failOnResult = failOnResult;
        }

        @Override
        protected byte[] serializeDurableResult(Object result) throws JsonProcessingException {
            if (failOnResult != null && failOnResult.equals(result)) {
                throw new JsonProcessingException("serialize failed") {};
            }
            return super.serializeDurableResult(result);
        }
    }
}
