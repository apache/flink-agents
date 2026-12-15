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
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.trace.ExecutionReporter;
import org.apache.flink.agents.api.trace.TraceContext;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.InMemoryActionStateStore;
import org.apache.flink.agents.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agents.runtime.async.ContinuationContext;
import org.apache.flink.agents.runtime.context.JavaRunnerContextImpl;
import org.apache.flink.agents.runtime.context.RunnerContextImpl;
import org.apache.flink.agents.runtime.context.RunnerContextImpl.ExecutionReportingContext;
import org.apache.flink.agents.runtime.lifecycle.ComponentExecutionListener;
import org.apache.flink.agents.runtime.memory.InteranlBaseLongTermMemory;
import org.apache.flink.agents.runtime.memory.IsolatedCachedMemoryStore;
import org.apache.flink.agents.runtime.memory.MemoryObjectImpl;
import org.apache.flink.agents.runtime.memory.MemoryScope;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.python.context.PythonRunnerContextImpl;
import org.apache.flink.agents.runtime.subgraph.SubgraphDefinition;
import org.apache.flink.agents.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agents.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.agents.runtime.utils.IdAllocatorSource;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.core.memory.DataInputDeserializer;
import org.apache.flink.core.memory.DataOutputSerializer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.apache.flink.agents.runtime.utils.TestEvents.occurrence;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/** Contract tests for {@link ActionTaskContextManager}. */
class ActionTaskContextManagerTest {

    /**
     * A failing runner context must not strand the continuation executor, which owns the async
     * thread pool and would otherwise keep non-daemon threads alive after the operator closes.
     */
    @Test
    void closeClosesContinuationExecutorWhenRunnerContextFails() throws Exception {
        ActionTaskContextManager mgr = newManager();
        RunnerContextImpl failingContext = mock(RunnerContextImpl.class);
        ContinuationActionExecutor continuationExecutor = mock(ContinuationActionExecutor.class);
        doThrow(new IllegalStateException("runner context close failed"))
                .when(failingContext)
                .close();

        setField(mgr, "runnerContext", failingContext);
        setField(mgr, "continuationActionExecutor", continuationExecutor);

        assertThatThrownBy(mgr::close)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("runner context close failed")
                // Contract 3: a lone failure arrives with nothing attached to it.
                .satisfies(thrown -> assertThat(thrown.getSuppressed()).isEmpty());

        org.mockito.InOrder order = inOrder(continuationExecutor, failingContext);
        order.verify(continuationExecutor).close();
        order.verify(failingContext).close();
    }

    /** The first failure is rethrown and the later one is attached as suppressed, never dropped. */
    @Test
    void closeReportsFirstFailureWithLaterOneSuppressed() throws Exception {
        ActionTaskContextManager mgr = newManager();
        RunnerContextImpl failingContext = mock(RunnerContextImpl.class);
        ContinuationActionExecutor failingExecutor = mock(ContinuationActionExecutor.class);
        doThrow(new IllegalStateException("runner context close failed"))
                .when(failingContext)
                .close();
        doThrow(new IllegalStateException("continuation executor close failed"))
                .when(failingExecutor)
                .close();

        setField(mgr, "runnerContext", failingContext);
        setField(mgr, "continuationActionExecutor", failingExecutor);

        assertThatThrownBy(mgr::close)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("continuation executor close failed")
                .satisfies(
                        thrown ->
                                assertThat(thrown.getSuppressed())
                                        .extracting(Throwable::getMessage)
                                        .containsExactly("runner context close failed"));
    }

    private static void setField(ActionTaskContextManager mgr, String name, Object value)
            throws Exception {
        Field field = ActionTaskContextManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(mgr, value);
    }

    @Test
    void perTaskContextsAreIsolatedAcrossPutGetRemove() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            ActionTask t1 = new JavaActionTask("k", occurrence(new InputEvent(1L)), action, 1L);
            ActionTask t2 = new JavaActionTask("k", occurrence(new InputEvent(2L)), action, 1L);

            // Contexts records are created explicitly; mutators never create one implicitly.
            mgr.createContexts(t1);
            mgr.createContexts(t2);

            ContinuationContext c1 = new ContinuationContext();
            mgr.putContinuationContext(t1, c1);
            mgr.putPythonAwaitableRef(t2, "ref-2");

            // Cross-task isolation: each contexts record only carries the entry it was given.
            assertThat(mgr.getContinuationContext(t1)).isSameAs(c1);
            assertThat(mgr.getContinuationContext(t2)).isNull();
            assertThat(mgr.getPythonAwaitableRef(t1)).isNull();
            assertThat(mgr.getPythonAwaitableRef(t2)).isEqualTo("ref-2");
            assertThat(mgr.hasContinuationContext(t1)).isTrue();
            assertThat(mgr.hasContinuationContext(t2)).isFalse();

            // Removing the whole contexts record wipes that task's contexts as a unit; the sibling
            // is intact.
            mgr.removeContexts(t1);
            assertThat(mgr.getPythonAwaitableRef(t2)).isEqualTo("ref-2");
            assertThat(mgr.hasContinuationContext(t2)).isFalse();
            mgr.removeContexts(t2);
        }
    }

    @Test
    void updatesBothSharedRunnerContextsOnPlanActivation() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            AgentPlan initial = newEmptyAgentPlan();
            AgentPlan replacement = newEmptyAgentPlan();
            PythonRunnerContextImpl pythonContext =
                    new PythonRunnerContextImpl(null, () -> {}, initial, null, "job", null);
            RunnerContextImpl javaContext =
                    mgr.createOrGetRunnerContext(
                            true, initial, null, null, "job", () -> {}, pythonContext, null);
            mgr.updateRootPlan(replacement, pythonContext);

            assertThat(javaContext.currentPlan()).isSameAs(replacement);
            assertThat(pythonContext.currentPlan()).isSameAs(replacement);
        }
    }

    @Test
    void createOrGetRunnerContextThrowsWhenPythonContextRequestedButNull() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            assertThatThrownBy(
                            () ->
                                    mgr.createOrGetRunnerContext(
                                            /* isJava */ false,
                                            /* agentPlan */ null,
                                            /* resourceCache */ null,
                                            /* metricGroup */ null,
                                            /* jobIdentifier */ "job",
                                            /* mailboxThreadChecker */ () -> {},
                                            /* pythonRunnerContext */ null,
                                            /* longTermMemory */ null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("PythonRunnerContextImpl has not been initialized");
        }
    }

    @Test
    void createAndSetRunnerContextBuildsFreshMemoryContextOnFirstCall() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            ActionTask t =
                    new JavaActionTask(
                            "k", occurrence(new InputEvent(1L)), TestActions.noopAction(), 1L);
            invokeCreateAndSetRunnerContext(mgr, t);

            // Production path: createAndSetRunnerContext pins the freshly created MemoryContext.
            assertThat(t.getRunnerContext()).isInstanceOf(JavaRunnerContextImpl.class);
            assertThat(t.getRunnerContext().getMemoryContext()).isNotNull();
        }
    }

    @Test
    void subgraphCallSharesItsMemoryScopeStoresButNotThePerActionJournal() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            MemoryScope scope = MemoryScope.isolated();
            mgr.getSubgraphCalls()
                    .register(
                            new SubgraphInvocation<>(
                                    "scoped", "k", mock(SubgraphDefinition.class), scope, null));

            Action action = TestActions.noopAction();
            ActionTask first =
                    new JavaActionTask(
                            "a",
                            occurrence(
                                    new SubgraphEvent(
                                            "scoped", occurrence(new InputEvent(1L)), true)),
                            action,
                            1L);
            ActionTask second =
                    new JavaActionTask(
                            "b",
                            occurrence(
                                    new SubgraphEvent(
                                            "scoped", occurrence(new InputEvent(2L)), true)),
                            action,
                            2L);
            // The runner context is shared and switched per task, so each memory context has to be
            // read right after its own task is prepared.
            invokeCreateAndSetRunnerContext(mgr, first);
            RunnerContextImpl.MemoryContext memoryA = first.getRunnerContext().getMemoryContext();
            invokeCreateAndSetRunnerContext(mgr, second);
            RunnerContextImpl.MemoryContext memoryB = second.getRunnerContext().getMemoryContext();

            // The update/observation journal belongs to the action ...
            assertThat(memoryB).isNotSameAs(memoryA);
            // ... while the stores belong to the call, so one action's writes stay readable.
            assertThat(memoryB.getSensoryMemStore()).isSameAs(scope.getSensoryMemStore());
            assertThat(memoryB.getShortTermMemStore()).isSameAs(scope.getShortTermMemStore());
            assertThat(memoryA.getSensoryMemStore()).isInstanceOf(IsolatedCachedMemoryStore.class);
        }
    }

    @Test
    void subgraphCallWithoutMemoryScopeInheritsRootStoresInsteadOfIsolating() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            mgr.getSubgraphCalls()
                    .register(
                            new SubgraphInvocation<>(
                                    "plain", "k", mock(SubgraphDefinition.class), null));

            ActionTask task =
                    new JavaActionTask(
                            "a",
                            occurrence(
                                    new SubgraphEvent(
                                            "plain", occurrence(new InputEvent(1L)), true)),
                            TestActions.noopAction(),
                            1L);
            invokeCreateAndSetRunnerContext(mgr, task);

            // A call that declares no memory policy gets no isolation: the root branch supplies
            // stores over the keyed memory state.
            RunnerContextImpl.MemoryContext memory = task.getRunnerContext().getMemoryContext();
            assertThat(memory.getSensoryMemStore())
                    .isNotInstanceOf(IsolatedCachedMemoryStore.class);
            assertThat(memory.getShortTermMemStore())
                    .isNotInstanceOf(IsolatedCachedMemoryStore.class);
        }
    }

    @Test
    void createAndSetRunnerContextPinsFreshContextsAndRestoresTaskSpecificContexts()
            throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            ActionTask taskA = new JavaActionTask("a", occurrence(new InputEvent(1L)), action, 1L);
            ActionTask taskB = new JavaActionTask("b", occurrence(new InputEvent(2L)), action, 2L);

            invokeCreateAndSetRunnerContext(mgr, taskA);
            RunnerContextImpl.MemoryContext memoryA = taskA.getRunnerContext().getMemoryContext();
            assertThat(memoryA).isNotNull();
            IdAllocatorSource idsA = taskA.getRunnerContext().getIdAllocatorSource();
            ContinuationContext continuationA =
                    ((JavaRunnerContextImpl) taskA.getRunnerContext()).getContinuationContext();

            invokeCreateAndSetRunnerContext(mgr, taskB);
            RunnerContextImpl.MemoryContext memoryB = taskB.getRunnerContext().getMemoryContext();
            assertThat(memoryB).isNotNull().isNotSameAs(memoryA);
            IdAllocatorSource idsB = taskB.getRunnerContext().getIdAllocatorSource();
            assertThat(idsB).isNotSameAs(idsA);
            ContinuationContext continuationB =
                    ((JavaRunnerContextImpl) taskB.getRunnerContext()).getContinuationContext();

            mgr.restore("a", taskA);
            assertThat(taskA.getRunnerContext().getMemoryContext()).isSameAs(memoryA);
            assertThat(taskA.getRunnerContext().getIdAllocatorSource()).isSameAs(idsA);
            assertThat(((JavaRunnerContextImpl) taskA.getRunnerContext()).getContinuationContext())
                    .isSameAs(continuationA);

            mgr.restore("b", taskB);
            assertThat(taskB.getRunnerContext().getMemoryContext()).isSameAs(memoryB);
            assertThat(taskB.getRunnerContext().getIdAllocatorSource()).isSameAs(idsB);
            assertThat(((JavaRunnerContextImpl) taskB.getRunnerContext()).getContinuationContext())
                    .isSameAs(continuationB);
        }
    }

    @Test
    void idCountersRestoreActiveCallAndSurviveContinuationTransfer() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            ActionTask caller = new JavaActionTask("k", occurrence(new InputEvent(1L)), action, 1L);
            invokeCreateAndSetRunnerContext(mgr, caller);
            RunnerContextImpl context = caller.getRunnerContext();
            IdAllocatorSource callerIds = context.getIdAllocatorSource();
            String callId =
                    context.prepareChatCall(
                            new ObjectMapper()
                                    .writeValueAsString(new ChatRequestEvent("model", List.of())));
            context.startSubgraphCall(callId);
            ActionTask chatTask =
                    new JavaActionTask("k", context.getPendingEvents().get(0), action, 2L);
            invokeCreateAndSetRunnerContext(mgr, chatTask);
            IdAllocatorSource activeIds = context.getIdAllocatorSource();
            assertThat(activeIds).isNotSameAs(callerIds);
            assertThat(context.getSubgraphInvocation())
                    .isSameAs(mgr.getSubgraphCalls().get(callId));

            mgr.restore("k", caller);
            assertThat(context.getIdAllocatorSource()).isSameAs(callerIds);
            assertThat(context.getSubgraphInvocation()).isNull();
            mgr.restore("k", chatTask);
            assertThat(context.getIdAllocatorSource()).isSameAs(activeIds);

            // A generated task may no longer carry the bootstrap event; keep the whole context.
            ActionTask continuation =
                    new JavaActionTask("k", occurrence(new Event("resume")), action, 2L);
            mgr.removeContexts(chatTask);
            mgr.transferContexts(chatTask, continuation, new DurableExecutionManager(null));
            invokeCreateAndSetRunnerContext(mgr, continuation);
            assertThat(context.getIdAllocatorSource()).isSameAs(activeIds);
            assertThat(context.getSubgraphInvocation())
                    .isSameAs(mgr.getSubgraphCalls().get(callId));
            mgr.restore("k", caller);
            assertThat(context.getIdAllocatorSource()).isSameAs(callerIds);
        }
    }

    @Test
    void restoreRestoresOrClearsDurableContext() throws Exception {
        DurableExecutionManager durableManager =
                new DurableExecutionManager(new InMemoryActionStateStore(false));
        try (ActionTaskContextManager mgr = newManager(durableManager)) {
            Action action = TestActions.noopAction();
            InputEvent event = occurrence(new InputEvent(1L));
            ActionTask taskA = new JavaActionTask("a", event, action, 1L);
            ActionTask taskB = new JavaActionTask("b", occurrence(new InputEvent(2L)), action, 2L);

            invokeCreateAndSetRunnerContext(mgr, taskA);
            ActionState actionState = new ActionState(event);
            durableManager.setupDurableExecutionContext(taskA, actionState, 0L);
            RunnerContextImpl.DurableExecutionContext durableContext =
                    taskA.getRunnerContext().getDurableExecutionContext();

            invokeCreateAndSetRunnerContext(mgr, taskB);
            mgr.restore("b", taskB);
            assertThat(taskB.getRunnerContext().getDurableExecutionContext()).isNull();

            mgr.restore("a", taskA);
            assertThat(taskA.getRunnerContext().getDurableExecutionContext())
                    .isSameAs(durableContext);
        }
    }

    @Test
    void sameKeyTasksSwitchLtmWithDistinctObservationIds() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            ActionTask suspended =
                    new JavaActionTask("k", occurrence(new InputEvent(1L)), action, 1L);
            ActionTask sibling =
                    new JavaActionTask("k", occurrence(new InputEvent(1L)), action, 1L);
            InteranlBaseLongTermMemory ltm = mock(InteranlBaseLongTermMemory.class);

            invokeCreateAndSetRunnerContext(mgr, suspended, ltm);
            invokeCreateAndSetRunnerContext(mgr, sibling, ltm);

            assertThat(suspended.getObservationId()).isNotEqualTo(sibling.getObservationId());
            verify(ltm).switchContext("k", suspended.getObservationId(), false);
            verify(ltm).switchContext("k", sibling.getObservationId(), false);
        }
    }

    @Test
    void transferContextsCopiesMemoryAndContinuationToNewTask() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            ActionTask from = new JavaActionTask("k", occurrence(new InputEvent(1L)), action, 1L);
            ActionTask to = new JavaActionTask("k", occurrence(new InputEvent(2L)), action, 1L);

            // Populate `from`'s runner context with a MemoryContext and ContinuationContext.
            invokeCreateAndSetRunnerContext(mgr, from);
            RunnerContextImpl.MemoryContext fromMemCtx = from.getRunnerContext().getMemoryContext();
            assertThat(fromMemCtx).isNotNull();
            from.markExecutionStartedNotified();
            OutputEvent bufferedBeforeYield = new OutputEvent("before-yield");
            from.getRunnerContext().sendEvent(bufferedBeforeYield);
            List<Event> liveBuffer = from.getRunnerContext().getPendingEvents();

            // Mirrors the production order: the operator removes the source record before
            // transferring (ActionExecutionOperator). transferContexts must therefore extract
            // everything from the source's runner context, not from its already-removed record.
            mgr.removeContexts(from);
            mgr.transferContexts(from, to, new DurableExecutionManager(null));

            // (a) Preparing `to` reuses the transferred MemoryContext instance.
            invokeCreateAndSetRunnerContext(mgr, to);
            assertThat(to.getRunnerContext().getMemoryContext()).isSameAs(fromMemCtx);

            // (b) Continuation context routed to `to`.
            assertThat(mgr.hasContinuationContext(to)).isTrue();

            // (c) The pending-event buffer is shared with the source's live buffer, so events
            // emitted before the suspend survive into the generated task.
            assertThat(to.getRunnerContext().getPendingEvents()).isSameAs(liveBuffer);
            assertThat(to.getRunnerContext().drainEventsAtActionFinish(null))
                    .containsExactly(bufferedBeforeYield);
            assertThat(liveBuffer).isEmpty();

            // (d) The removed source record fails fast on access.
            assertThatThrownBy(() -> mgr.getContinuationContext(from))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("Missing contexts for action task");

            // (e) Persisted Action lifecycle state follows the continuation task.
            assertThat(to.isExecutionStartedNotified()).isTrue();
        }
    }

    @Test
    void componentReportsKeepTheirIdentityAcrossContinuationTasksAndRestore() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            ActionTask from = new JavaActionTask("k", occurrence(new InputEvent(1L)), action, 1L);
            ActionTask to =
                    new JavaActionTask(
                            "k",
                            occurrence(new InputEvent(1L)),
                            action,
                            1L,
                            from.getTraceContext());
            RecordingComponentListener listener = new RecordingComponentListener();
            AtomicInteger factoryInvocations = new AtomicInteger();
            Function<ActionTask, ExecutionReportingContext> factory =
                    task -> {
                        factoryInvocations.incrementAndGet();
                        return new ExecutionReportingContext(
                                task.getTraceContext(), List.of(listener));
                    };

            invokeCreateAndSetRunnerContext(mgr, from, factory);
            ExecutionReportingContext reportingContext =
                    from.getRunnerContext().getExecutionReportingContext();
            from.getRunnerContext()
                    .reportExecutionCreated(
                            "call-1", ExecutionReporter.EntityTypes.TOOL, "slow-tool", Map.of());

            mgr.removeContexts(from);
            mgr.transferContexts(from, to, new DurableExecutionManager(null));
            invokeCreateAndSetRunnerContext(mgr, to, factory);
            assertThat(to.getRunnerContext().getExecutionReportingContext())
                    .isSameAs(reportingContext);
            to.getRunnerContext()
                    .reportExecutionStarted(
                            "call-1", ExecutionReporter.EntityTypes.TOOL, "slow-tool", Map.of());

            ActionTask other =
                    new JavaActionTask("other", occurrence(new InputEvent(2L)), action, 2L);
            invokeCreateAndSetRunnerContext(
                    mgr,
                    other,
                    task -> new ExecutionReportingContext(task.getTraceContext(), List.of()));
            mgr.restore("k", to);
            assertThat(to.getRunnerContext().getExecutionReportingContext())
                    .isSameAs(reportingContext);
            to.getRunnerContext()
                    .reportExecutionSucceeded(
                            "call-1", ExecutionReporter.EntityTypes.TOOL, "slow-tool", Map.of());

            assertThat(factoryInvocations.get()).isOne();
            assertThat(listener.records)
                    .extracting(TraceRecord::getStatus)
                    .containsExactly(
                            TraceRecord.Statuses.CREATED,
                            TraceRecord.Statuses.STARTED,
                            TraceRecord.Statuses.SUCCESS);
            assertThat(listener.records)
                    .allSatisfy(
                            record -> {
                                assertThat(record.getContext().getEntityName())
                                        .isEqualTo("slow-tool");
                                assertThat(record.getContext().getExecutionId())
                                        .isEqualTo(
                                                listener.records
                                                        .get(0)
                                                        .getContext()
                                                        .getExecutionId())
                                        .isNotBlank();
                                assertThat(record.getContext().getParentExecutionId())
                                        .isEqualTo(from.getTraceContext().getExecutionId());
                            });
        }
    }

    @Test
    void componentReportsRemainIsolatedWhenRestoringDifferentActions() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            ActionTask taskA = new JavaActionTask("a", occurrence(new InputEvent(1L)), action, 1L);
            ActionTask taskB = new JavaActionTask("b", occurrence(new InputEvent(2L)), action, 2L);
            List<TraceRecord> records = new ArrayList<>();
            Function<ActionTask, ExecutionReportingContext> factory =
                    task ->
                            new ExecutionReportingContext(
                                    task.getTraceContext(), List.of(records::add));

            invokeCreateAndSetRunnerContext(mgr, taskA, factory);
            taskA.getRunnerContext()
                    .reportExecutionCreated(
                            "call-1", ExecutionReporter.EntityTypes.LLM, "model-a", Map.of());
            invokeCreateAndSetRunnerContext(mgr, taskB, factory);
            assertThat(taskB.getRunnerContext()).isSameAs(taskA.getRunnerContext());
            taskB.getRunnerContext()
                    .reportExecutionStarted(
                            "call-2", ExecutionReporter.EntityTypes.LLM, "model-a", Map.of());

            mgr.restore("a", taskA);
            taskA.getRunnerContext()
                    .reportExecutionStarted(
                            "call-1", ExecutionReporter.EntityTypes.LLM, "model-a", Map.of());
            taskA.getRunnerContext()
                    .reportExecutionSucceeded(
                            "call-1", ExecutionReporter.EntityTypes.LLM, "model-a", Map.of());
            mgr.restore("b", taskB);
            taskB.getRunnerContext()
                    .reportExecutionSucceeded(
                            "call-2", ExecutionReporter.EntityTypes.LLM, "model-a", Map.of());

            assertThat(records).hasSize(5);
            String executionA = records.get(0).getContext().getExecutionId();
            String executionB = records.get(1).getContext().getExecutionId();
            assertThat(executionA).isNotBlank().isNotEqualTo(executionB);
            assertThat(executionB).isNotBlank();
            assertThat(List.of(records.get(0), records.get(2), records.get(3)))
                    .allSatisfy(
                            record -> {
                                assertThat(record.getContext().getExecutionId())
                                        .isEqualTo(executionA);
                                assertThat(record.getContext().getParentExecutionId())
                                        .isEqualTo(taskA.getTraceContext().getExecutionId());
                            });
            assertThat(List.of(records.get(1), records.get(4)))
                    .allSatisfy(
                            record -> {
                                assertThat(record.getContext().getExecutionId())
                                        .isEqualTo(executionB);
                                assertThat(record.getContext().getParentExecutionId())
                                        .isEqualTo(taskB.getTraceContext().getExecutionId());
                            });
        }
    }

    @Test
    void removingContextsReplacesListenersWithoutRewritingTheSuppliedIdentity() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            ActionTask task =
                    new JavaActionTask(
                            "k", occurrence(new InputEvent(1L)), TestActions.noopAction(), 1L);
            List<RecordingComponentListener> created = new ArrayList<>();
            Function<ActionTask, ExecutionReportingContext> factory =
                    actionTask -> {
                        RecordingComponentListener listener = new RecordingComponentListener();
                        created.add(listener);
                        return new ExecutionReportingContext(
                                actionTask.getTraceContext(), List.of(listener));
                    };

            invokeCreateAndSetRunnerContext(mgr, task, factory);
            task.getRunnerContext()
                    .reportExecutionStarted(
                            "call-1", ExecutionReporter.EntityTypes.LLM, "model-a", Map.of());

            mgr.removeContexts(task);
            invokeCreateAndSetRunnerContext(mgr, task, factory);
            task.getRunnerContext()
                    .reportExecutionSucceeded(
                            "call-1", ExecutionReporter.EntityTypes.LLM, "model-a", Map.of());

            // A released contexts record starts a fresh reporting context on the next preparation.
            assertThat(created).hasSize(2);
            assertThat(created.get(0).records)
                    .extracting(TraceRecord::getStatus)
                    .containsExactly(TraceRecord.Statuses.STARTED);
            assertThat(created.get(1).records)
                    .extracting(TraceRecord::getStatus)
                    .containsExactly(TraceRecord.Statuses.SUCCESS);
            assertThat(created.get(1).records.get(0).getContext().getExecutionId())
                    .isEqualTo("call-1")
                    .isEqualTo(created.get(0).records.get(0).getContext().getExecutionId());
        }
    }

    @Test
    void activeExecutionReportsDoNotEnterActionTaskState() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            InputEvent input = occurrence(new InputEvent(1L));
            Action action = TestActions.noopAction();
            TraceContext actionContext =
                    TraceContext.forAction(
                            TraceContext.forInputRun("k", "agent"),
                            action.getName(),
                            input.getId().toString());
            ActionTask task = new JavaActionTask("k", input, action, 1L, actionContext);
            invokeCreateAndSetRunnerContext(
                    mgr,
                    task,
                    actionTask ->
                            new ExecutionReportingContext(
                                    actionTask.getTraceContext(),
                                    List.of(new RecordingComponentListener())));
            task.getRunnerContext()
                    .reportExecutionStarted(
                            "call-1",
                            ExecutionReporter.EntityTypes.TOOL,
                            "search",
                            Map.of("toolCallId", "call-1"));
            task.markExecutionStartedNotified();

            TypeSerializer<ActionTask> serializer =
                    TypeInformation.of(ActionTask.class)
                            .createSerializer(new SerializerConfigImpl());
            DataOutputSerializer output = new DataOutputSerializer(512);
            serializer.serialize(task, output);
            ActionTask restored =
                    serializer.deserialize(new DataInputDeserializer(output.getCopyOfBuffer()));

            assertThat(restored.getTraceContext()).isEqualTo(task.getTraceContext());
            assertThat(restored.isExecutionStartedNotified()).isTrue();
            assertThat(restored.getRunnerContext()).isNull();
        }
    }

    @Test
    void transferContextsSharesPendingEventsBufferWithGeneratedTask() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            ActionTask from = new JavaActionTask("k", occurrence(new InputEvent(1L)), action, 1L);
            ActionTask to = new JavaActionTask("k", occurrence(new InputEvent(1L)), action, 1L);

            invokeCreateAndSetRunnerContext(mgr, from);
            OutputEvent bufferedBeforeYield = new OutputEvent("before-yield");
            from.getRunnerContext().sendEvent(bufferedBeforeYield);
            List<Event> liveBuffer = from.getRunnerContext().getPendingEvents();

            mgr.transferContexts(from, to, new DurableExecutionManager(null));
            invokeCreateAndSetRunnerContext(mgr, to);

            assertThat(to.getRunnerContext().getPendingEvents()).isSameAs(liveBuffer);
            assertThat(to.getRunnerContext().drainEventsAtActionYield(null)).isEmpty();
            assertThat(liveBuffer).containsExactly(bufferedBeforeYield);
            assertThat(to.getRunnerContext().drainEventsAtActionFinish(null))
                    .containsExactly(bufferedBeforeYield);
            assertThat(liveBuffer).isEmpty();
        }
    }

    @Test
    void transferContextsRecreatesIdentityContinuationContextsAfterCleanup() throws Exception {
        DurableExecutionManager durableManager =
                new DurableExecutionManager(new InMemoryActionStateStore(false));
        try (ActionTaskContextManager mgr = newManager(durableManager)) {
            Action action = TestActions.noopAction();
            InputEvent event = occurrence(new InputEvent(1L));
            ActionTask task = new JavaActionTask("k", event, action, 1L);

            invokeCreateAndSetRunnerContext(mgr, task);
            RunnerContextImpl.MemoryContext memoryContext =
                    task.getRunnerContext().getMemoryContext();
            ContinuationContext continuationContext =
                    ((JavaRunnerContextImpl) task.getRunnerContext()).getContinuationContext();
            List<Event> pendingEvents = task.getRunnerContext().getPendingEvents();

            durableManager.setupDurableExecutionContext(task, new ActionState(event), 0L);
            RunnerContextImpl.DurableExecutionContext durableContext =
                    task.getRunnerContext().getDurableExecutionContext();

            // Python generator continuations return `this` as the generated task, so from==to.
            // Verify the remove-then-transfer-to-self cycle preserves all context instances.
            mgr.removeContexts(task);
            durableManager.removeDurableContext(task);
            mgr.transferContexts(task, task, durableManager);
            invokeCreateAndSetRunnerContext(mgr, task);

            assertThat(task.getRunnerContext().getMemoryContext()).isSameAs(memoryContext);
            assertThat(((JavaRunnerContextImpl) task.getRunnerContext()).getContinuationContext())
                    .isSameAs(continuationContext);
            assertThat(task.getRunnerContext().getPendingEvents()).isSameAs(pendingEvents);
            assertThat(durableManager.getDurableContext(task)).isSameAs(durableContext);
            assertThat(task.getRunnerContext().getDurableExecutionContext())
                    .isSameAs(durableContext);
        }
    }

    @Test
    void transferContextsRoutesDurableContextThroughManager() throws Exception {
        try (ActionTaskContextManager mgr = newManager()) {
            Action action = TestActions.noopAction();
            InputEvent event = occurrence(new InputEvent(1L));
            ActionTask from = new JavaActionTask("k", event, action, 1L);
            ActionTask to = new JavaActionTask("k", occurrence(new InputEvent(2L)), action, 1L);

            invokeCreateAndSetRunnerContext(mgr, from);

            // Spy on DEM backed by a real InMemoryActionStateStore so spied internals don't
            // NPE. The store doesn't really need to be exercised — we only verify the
            // putDurableContext call site at ActionTaskContextManager.java:271-273.
            DurableExecutionManager spyDem =
                    spy(new DurableExecutionManager(new InMemoryActionStateStore(false)));

            // Attach a DurableExecutionContext to `from`'s runner context. The persister is
            // the DEM itself (DurableExecutionManager implements ActionStatePersister at
            // DurableExecutionManager.java:78). ActionState ctor needs an Event so getCallResults()
            // returns a non-null list inside the DurableExecutionContext ctor.
            ActionState actionState = new ActionState(event);
            RunnerContextImpl.DurableExecutionContext durableCtx =
                    new RunnerContextImpl.DurableExecutionContext(
                            "k", 0L, action, event, actionState, spyDem);
            from.getRunnerContext().setDurableExecutionContext(durableCtx);

            mgr.transferContexts(from, to, spyDem);

            // The durable-context branch routes via the DEM's putDurableContext, satisfying
            // the no-manager-to-manager-references design constraint (DEM passed as a
            // parameter, not held as a field).
            verify(spyDem)
                    .putDurableContext(
                            eq(to), any(RunnerContextImpl.DurableExecutionContext.class));
        }
    }

    @Test
    void closeIsIdempotent() throws Exception {
        // Not using try-with-resources here because we want to call close() explicitly twice.
        ActionTaskContextManager mgr = newManager();
        ActionTask t =
                new JavaActionTask(
                        "k", occurrence(new InputEvent(1L)), TestActions.noopAction(), 1L);
        invokeCreateAndSetRunnerContext(mgr, t);

        // First close() shuts down the runner context and the continuation executor
        // (ActionTaskContextManager.java:319-330). The second close() must be a no-op:
        // runnerContext is nulled and ContinuationActionExecutor.close() is backed by
        // ExecutorService.shutdownNow() which is itself idempotent.
        mgr.close();
        mgr.close();
    }

    /**
     * Shared helper: install a runner context on {@code task} using mocked collaborators. Used by
     * tests that need a fully wired runner context but do not care about the collaborator details.
     */
    private static void invokeCreateAndSetRunnerContext(
            ActionTaskContextManager mgr, ActionTask task) {
        invokeCreateAndSetRunnerContext(mgr, task, null, null);
    }

    private static void invokeCreateAndSetRunnerContext(
            ActionTaskContextManager mgr,
            ActionTask task,
            InteranlBaseLongTermMemory longTermMemory) {
        invokeCreateAndSetRunnerContext(mgr, task, longTermMemory, null);
    }

    private static void invokeCreateAndSetRunnerContext(
            ActionTaskContextManager mgr,
            ActionTask task,
            Function<ActionTask, ExecutionReportingContext> executionReportingContextFactory) {
        invokeCreateAndSetRunnerContext(mgr, task, null, executionReportingContextFactory);
    }

    @SuppressWarnings("unchecked")
    private static void invokeCreateAndSetRunnerContext(
            ActionTaskContextManager mgr,
            ActionTask task,
            InteranlBaseLongTermMemory longTermMemory,
            Function<ActionTask, ExecutionReportingContext> executionReportingContextFactory) {
        AgentPlan plan = newEmptyAgentPlan();
        ResourceCache cache = mock(ResourceCache.class);
        FlinkAgentsMetricGroupImpl metricGroup =
                mock(FlinkAgentsMetricGroupImpl.class, RETURNS_DEEP_STUBS);
        MapState<String, MemoryObjectImpl.MemoryItem> sensoryMem = mock(MapState.class);
        MapState<String, MemoryObjectImpl.MemoryItem> shortTermMem = mock(MapState.class);
        mgr.createAndSetRunnerContext(
                task,
                "k",
                plan,
                cache,
                metricGroup,
                "job",
                () -> {},
                sensoryMem,
                shortTermMem,
                /* pythonRunnerContext */ null,
                longTermMemory,
                executionReportingContextFactory);
    }

    /** Collects the complete records received by a consumer. */
    private static final class RecordingComponentListener implements ComponentExecutionListener {
        private final List<TraceRecord> records = new ArrayList<>();

        @Override
        public void onExecutionReported(TraceRecord record) {
            records.add(record);
        }
    }

    private static AgentPlan newEmptyAgentPlan() {
        return new AgentPlan(new HashMap<>(), new HashMap<>());
    }

    private static ActionTaskContextManager newManager() {
        return newManager(new DurableExecutionManager(null));
    }

    private static ActionTaskContextManager newManager(DurableExecutionManager durableExecManager) {
        // The operator is only touched to re-establish the current key during a restore; a mock is
        // sufficient for these contract tests. The continuation executor runs synchronously here
        // (null mailbox lock), so the parallel-MVP hand-off is exercised elsewhere.
        return new ActionTaskContextManager(
                mock(ActionExecutionOperator.class),
                durableExecManager,
                1,
                TypeInformation.of(Event.class).createSerializer(new SerializerConfigImpl()));
    }
}
