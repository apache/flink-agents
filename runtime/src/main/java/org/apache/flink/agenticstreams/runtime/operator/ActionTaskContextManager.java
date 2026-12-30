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
import org.apache.flink.agenticstreams.api.event.MemoryEvent;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agenticstreams.runtime.async.ContinuationContext;
import org.apache.flink.agenticstreams.runtime.context.JavaRunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl.ExecutionReportingContext;
import org.apache.flink.agenticstreams.runtime.memory.CachedMemoryStore;
import org.apache.flink.agenticstreams.runtime.memory.InteranlBaseLongTermMemory;
import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl;
import org.apache.flink.agenticstreams.runtime.memory.MemoryScope;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.operator.parallel.ParallelExecutionContextLifecycle;
import org.apache.flink.agenticstreams.runtime.operator.parallel.ParallelExecutionLock;
import org.apache.flink.agenticstreams.runtime.python.context.PythonRunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphCallManager;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.agenticstreams.runtime.timer.TimerOperation;
import org.apache.flink.agenticstreams.runtime.utils.DeterministicIdAllocator;
import org.apache.flink.agenticstreams.runtime.utils.IdAllocatorSource;
import org.apache.flink.agenticstreams.runtime.utils.RuntimeIdentity;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.Preconditions;
import org.apache.flink.util.function.ThrowingRunnable;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Owns the per-{@link ActionTask} runtime context bookkeeping for {@link ActionExecutionOperator}.
 *
 * <p>Owned state:
 *
 * <ul>
 *   <li>The shared (Java) {@link RunnerContextImpl} that is reused across action tasks via {@link
 *       RunnerContextImpl#switchActionContext}.
 *   <li>A single per-{@link ActionTask} contexts record ({@link ActionTaskContexts}) that survives
 *       across the boundary between a finishing action and the action it generates: memory context,
 *       continuation context (for async Java actions), the Python awaitable reference, and the call
 *       reporting state, created, transferred, and removed as one unit.
 *   <li>The {@link ContinuationActionExecutor} thread pool used to run async Java continuations.
 * </ul>
 *
 * <p>The manager is fully constructed in the operator's {@code open()} with the configured
 * async-thread count from the agent plan, so it has no separate open step.
 *
 * <p>The Python {@link RunnerContextImpl} stays owned by {@link PythonBridgeManager} is passed in
 * when a method needs them.
 *
 * <p>On resumption, a worker looks up the task's saved contexts and obtains its durable context
 * from {@link DurableExecutionManager}. At mailbox handoff the worker supplies both bindings
 * directly. Both paths restore the Flink key before binding the runner.
 */
class ActionTaskContextManager implements AutoCloseable {

    private final ActionExecutionOperator<?, ?> operator;
    private final DurableExecutionManager durableExecManager;
    private final TypeSerializer<Event> eventSerializer;
    private final boolean usesBatchStateBackend;

    private RunnerContextImpl runnerContext;
    private final SubgraphCallManager subgraphCalls = new SubgraphCallManager();

    private final Map<ActionTask, ActionTaskContexts> actionTaskContexts;

    private ContinuationActionExecutor continuationActionExecutor;

    ActionTaskContextManager(
            ActionExecutionOperator<?, ?> operator,
            DurableExecutionManager durableExecManager,
            int numAsyncThreads,
            TypeSerializer<Event> eventSerializer,
            boolean usesBatchStateBackend) {
        this(
                operator,
                durableExecManager,
                numAsyncThreads,
                () -> {},
                null,
                eventSerializer,
                usesBatchStateBackend);
    }

    ActionTaskContextManager(
            ActionExecutionOperator<?, ?> operator,
            DurableExecutionManager durableExecManager,
            int numAsyncThreads,
            Runnable asyncThreadCleanup,
            @Nullable ParallelExecutionLock parallelExecutionLock,
            TypeSerializer<Event> eventSerializer,
            boolean usesBatchStateBackend) {
        this.eventSerializer = eventSerializer;
        this.usesBatchStateBackend = usesBatchStateBackend;
        this.operator = operator;
        this.durableExecManager = durableExecManager;
        this.actionTaskContexts = new HashMap<>();
        this.continuationActionExecutor =
                new ContinuationActionExecutor(
                        numAsyncThreads,
                        asyncThreadCleanup,
                        parallelExecutionLock,
                        new ParallelExecutionContextLifecycle() {
                            @Override
                            public void suspend(Object key, ActionTask task) {
                                operator.suspendActionForParallelEngine(
                                        task, requireContexts(task));
                            }

                            @Override
                            public void resume(Object key, ActionTask task) {
                                operator.resumeActionForParallelEngine(key, task);
                            }
                        });
    }

    SubgraphCallManager getSubgraphCalls() {
        return subgraphCalls;
    }

    /**
     * The id counters of one action execution: its caller-side facts captured once, plus one
     * counter per call target created on first use. Living in the task's contexts record gives them
     * the two lifetimes they need — a replay builds a fresh record and counts from zero again,
     * reproducing the ids whose results the original run recorded, while {@link #transferContexts}
     * carries this same source to a successor so a suspend/resume keeps counting instead of
     * reissuing ids.
     */
    private static IdAllocatorSource newIdAllocators(ActionTask task) {
        String executionId =
                RuntimeIdentity.deriveActionExecutionId(
                        task.getEvent(), task.getAction().getName());
        Map<String, DeterministicIdAllocator> byTarget = new HashMap<>();
        return targetName ->
                byTarget.computeIfAbsent(
                        targetName, name -> new DeterministicIdAllocator(executionId, name));
    }

    /**
     * Mutable holder for every per-task context except durable execution. The pending output events
     * live here rather than in the memory context because they are an output buffer, not memory.
     */
    static final class ActionTaskContexts {
        @Nullable private RunnerContextImpl.MemoryContext memoryContext;
        @Nullable private ContinuationContext continuationContext;
        @Nullable private String pythonAwaitableRef;
        @Nullable private RunnerContextImpl.ResourceScope resourceScope;
        @Nullable private IdAllocatorSource idAllocators;
        @Nullable private SubgraphInvocation<?> subgraphInvocation;
        private final List<Event> pendingEvents = new ArrayList<>();
        private RuntimeIdentity.OutputIdentityAllocator outputIdentities;
        private final List<TimerOperation> timerOperations = new ArrayList<>();
        @Nullable private ExecutionReportingContext executionReportingContext;
        @Nullable private String contextKey;
        @Nullable private ThrowingRunnable<Exception> subgraphBootstrapDispatcher;

        /** Whether the task currently owns the shared context on a parallel worker. */
        boolean workerContextActive;

        ContinuationContext requireContinuationContext() {
            return Preconditions.checkNotNull(
                    continuationContext, "Missing continuation context for Java action task");
        }
    }

    boolean hasContexts(ActionTask actionTask) {
        return actionTaskContexts.containsKey(actionTask);
    }

    /**
     * Creates the task's contexts record if absent. Idempotent, for callers that need the record
     * before wiring (the operator attaches a sub-agent scope before {@link
     * #createAndSetRunnerContext}).
     */
    void ensureContexts(ActionTask actionTask) {
        if (!hasContexts(actionTask)) {
            createContexts(actionTask);
        }
    }

    /**
     * Explicitly creates the single contexts record for a task. Fails if one already exists so that
     * creation is always intentional and destroyed contexts can never be silently resurrected by a
     * stray mutator call.
     */
    void createContexts(ActionTask actionTask) {
        Preconditions.checkState(
                !actionTaskContexts.containsKey(actionTask),
                "Contexts already exist for action task");
        actionTaskContexts.put(actionTask, new ActionTaskContexts());
    }

    /**
     * Returns the existing contexts record for a task, failing fast if it was never created or
     * removed.
     */
    private ActionTaskContexts requireContexts(ActionTask actionTask) {
        return Preconditions.checkNotNull(
                actionTaskContexts.get(actionTask), "Missing contexts for action task");
    }

    /**
     * Removes the whole per-task contexts record as one unit. Fails if there is nothing to remove.
     */
    ActionTaskContexts removeContexts(ActionTask actionTask) {
        ActionTaskContexts contexts = actionTaskContexts.remove(actionTask);
        Preconditions.checkState(contexts != null, "No contexts to remove for action task");
        return contexts;
    }

    /**
     * Returns a runner context for an action's exec language.
     *
     * <p>For Java actions, lazily creates a single {@link JavaRunnerContextImpl} that is reused for
     * every Java action. For Python actions, returns the supplied {@link PythonRunnerContextImpl}
     * (owned by {@link PythonBridgeManager}). Throws {@link IllegalStateException} if a Python
     * context is requested but none was provided, or if the continuation executor has not been
     * initialized.
     *
     * @param isJava {@code true} if the action is a Java action, {@code false} if Python.
     * @param agentPlan the agent plan, used when creating the Java runner context.
     * @param resourceCache the resource cache, used when creating the Java runner context.
     * @param metricGroup the agent metric group.
     * @param jobIdentifier the job identifier.
     * @param mailboxThreadChecker hook used by runner contexts to assert mailbox-thread access.
     * @param pythonRunnerContext the pre-built Python runner context, or {@code null} for Java.
     * @return the runner context appropriate for the action's exec language.
     */
    RunnerContextImpl createOrGetRunnerContext(
            boolean isJava,
            AgentPlan agentPlan,
            ResourceCache resourceCache,
            FlinkAgentsMetricGroupImpl metricGroup,
            String jobIdentifier,
            Runnable mailboxThreadChecker,
            PythonRunnerContextImpl pythonRunnerContext,
            @Nullable InteranlBaseLongTermMemory longTermMemory) {
        if (isJava) {
            if (runnerContext == null) {
                if (continuationActionExecutor == null) {
                    throw new IllegalStateException(
                            "ContinuationActionExecutor has not been initialized.");
                }
                runnerContext =
                        new JavaRunnerContextImpl(
                                metricGroup,
                                mailboxThreadChecker,
                                agentPlan,
                                resourceCache,
                                jobIdentifier,
                                continuationActionExecutor,
                                eventSerializer,
                                usesBatchStateBackend);
                if (longTermMemory != null) {
                    runnerContext.setLongTermMemory(longTermMemory);
                }
            }
            return runnerContext;
        } else {
            if (pythonRunnerContext == null) {
                throw new IllegalStateException(
                        "PythonRunnerContextImpl has not been initialized.");
            }
            return pythonRunnerContext;
        }
    }

    /**
     * Resolves the runner context for the given action task, switches it to that task's action, and
     * wires its memory, continuation, and Python-awaitable contexts.
     *
     * <p>Steps:
     *
     * <ol>
     *   <li>Selects a Java or Python runner context based on the action's {@code Exec} type.
     *   <li>Reuses any existing {@link RunnerContextImpl.MemoryContext} for this task; otherwise
     *       builds one over the enclosing subgraph call's {@link MemoryScope} stores when it
     *       carries any, or over the supplied sensory/short-term memory states.
     *   <li>Creates or reuses the per-Action call reporting context and wires it onto the runner
     *       context.
     *   <li>Calls {@link RunnerContextImpl#switchActionContext} so the shared context now points at
     *       this Action's name, memory, key namespace, and call reporting context.
     *   <li>For Java contexts, attaches a continuation context (re-used if the task is resuming
     *       from an async suspend, fresh otherwise).
     *   <li>For Python contexts, attaches the per-task awaitable reference (or {@code null} if the
     *       awaitable was lost across a checkpoint restore — the action will then re-execute).
     *   <li>For parallel workers, installs the subgraph bootstrap dispatcher for this task.
     * </ol>
     *
     * @param actionTask the task to be set up before execution.
     * @param contextKey the textual key shared by LTM isolation and framework observation events.
     * @param agentPlan the agent plan.
     * @param resourceCache the resource cache.
     * @param metricGroup the agent metric group.
     * @param jobIdentifier the job identifier.
     * @param mailboxThreadChecker hook used to assert mailbox-thread access from runner contexts.
     * @param subgraphBootstrapDispatcher starts a graph call immediately on a worker.
     * @param sensoryMemState keyed map state backing sensory memory.
     * @param shortTermMemState keyed map state backing short-term memory.
     * @param pythonRunnerContext the Python runner context, or {@code null} when no Python runtime
     *     is initialized.
     * @return the task's bound contexts, retained by the execution through mailbox handoff.
     */
    ActionTaskContexts createAndSetRunnerContext(
            ActionTask actionTask,
            String contextKey,
            AgentPlan agentPlan,
            ResourceCache resourceCache,
            FlinkAgentsMetricGroupImpl metricGroup,
            String jobIdentifier,
            Runnable mailboxThreadChecker,
            @Nullable ThrowingRunnable<Exception> subgraphBootstrapDispatcher,
            MapState<String, MemoryObjectImpl.MemoryItem> sensoryMemState,
            MapState<String, MemoryObjectImpl.MemoryItem> shortTermMemState,
            PythonRunnerContextImpl pythonRunnerContext,
            @Nullable InteranlBaseLongTermMemory longTermMemory,
            @Nullable
                    Function<ActionTask, ExecutionReportingContext>
                            executionReportingContextFactory) {
        if (!hasContexts(actionTask)) {
            // First preparation of a root task materializes its contexts. Re-preparations of a
            // suspended task, or preparation of a generated successor, already have one (created by
            // transferContexts), so we never recreate here.
            createContexts(actionTask);
        }
        ActionTaskContexts taskContexts = requireContexts(actionTask);
        if (taskContexts.idAllocators == null) {
            taskContexts.idAllocators = newIdAllocators(actionTask);
            taskContexts.outputIdentities =
                    new RuntimeIdentity.OutputIdentityAllocator(
                            RuntimeIdentity.deriveActionExecutionId(
                                    actionTask.getEvent(), actionTask.getAction().getName()));
        }
        if (actionTask.getEvent() instanceof SubgraphEvent) {
            taskContexts.subgraphInvocation =
                    subgraphCalls.get(((SubgraphEvent) actionTask.getEvent()).getInvocationId());
        }
        SubgraphInvocation<?> call = taskContexts.subgraphInvocation;
        if (call != null) {
            taskContexts.resourceScope = call.getResourceScope();
            MemoryScope memoryScope = call.getMemoryScope();
            // Share the call's stores, not the per-action update/observation journal. A call
            // without a memory scope inherits the root stores wired below.
            if (memoryScope != null && taskContexts.memoryContext == null) {
                taskContexts.memoryContext =
                        new RunnerContextImpl.MemoryContext(
                                memoryScope.getSensoryMemStore(),
                                memoryScope.getShortTermMemStore());
            }
        }
        RunnerContextImpl context;
        if (actionTask.action.getExec() instanceof JavaFunction) {
            context =
                    createOrGetRunnerContext(
                            true,
                            agentPlan,
                            resourceCache,
                            metricGroup,
                            jobIdentifier,
                            mailboxThreadChecker,
                            pythonRunnerContext,
                            longTermMemory);
        } else if (actionTask.action.getExec() instanceof PythonFunction) {
            context =
                    createOrGetRunnerContext(
                            false,
                            agentPlan,
                            resourceCache,
                            metricGroup,
                            jobIdentifier,
                            mailboxThreadChecker,
                            pythonRunnerContext,
                            longTermMemory);
        } else {
            throw new IllegalStateException(
                    "Unsupported action type: " + actionTask.action.getExec().getClass());
        }

        if (taskContexts.memoryContext == null) {
            taskContexts.memoryContext =
                    new RunnerContextImpl.MemoryContext(
                            new CachedMemoryStore(sensoryMemState),
                            new CachedMemoryStore(shortTermMemState));
        }
        taskContexts.contextKey = contextKey;
        taskContexts.subgraphBootstrapDispatcher = subgraphBootstrapDispatcher;
        if (taskContexts.executionReportingContext == null
                && executionReportingContextFactory != null) {
            taskContexts.executionReportingContext =
                    executionReportingContextFactory.apply(actionTask);
        }
        if (context instanceof JavaRunnerContextImpl && taskContexts.continuationContext == null) {
            taskContexts.continuationContext = new ContinuationContext();
        }
        bindRunnerContext(
                actionTask,
                context,
                taskContexts,
                durableExecManager.getDurableContext(actionTask));
        context.setSubgraphBootstrapDispatcher(subgraphBootstrapDispatcher);
        return taskContexts;
    }

    /**
     * Restores the task's key and saved bindings after the worker reacquires the execution lock.
     * The task must have an existing, suspended contexts record.
     */
    ActionTaskContexts restore(Object key, ActionTask actionTask) {
        ActionTaskContexts contexts = requireContexts(actionTask);
        Preconditions.checkState(!contexts.workerContextActive, "Action is already active.");
        restore(key, actionTask, contexts, durableExecManager.getDurableContext(actionTask));
        actionTask
                .getRunnerContext()
                .setSubgraphBootstrapDispatcher(contexts.subgraphBootstrapDispatcher);
        return contexts;
    }

    /** Rebinds the shared runner using the task's original contexts. */
    void restore(
            Object key,
            ActionTask actionTask,
            ActionTaskContexts contexts,
            @Nullable RunnerContextImpl.DurableExecutionContext durableContext) {
        operator.setCurrentKey(key);
        RunnerContextImpl context =
                Preconditions.checkNotNull(
                        actionTask.getRunnerContext(), "Missing runner context for action task");
        bindRunnerContext(actionTask, context, contexts, durableContext);
    }

    /** Binds the fields shared by action execution and mailbox settlement. */
    private void bindRunnerContext(
            ActionTask task,
            RunnerContextImpl context,
            ActionTaskContexts contexts,
            @Nullable RunnerContextImpl.DurableExecutionContext durableContext) {
        context.switchActionContext(
                task.action.getName(),
                Preconditions.checkNotNull(
                        contexts.memoryContext, "Missing memory context for action task"),
                contexts.pendingEvents,
                task.getKey(),
                contexts.contextKey,
                task.getObservationId(),
                MemoryEvent.isMemoryType(task.event.getType()),
                contexts.executionReportingContext);
        context.setResourceScope(contexts.resourceScope);
        context.setTimerOperations(contexts.timerOperations);
        context.setIdAllocatorSource(contexts.idAllocators);
        context.setOutputIdentities(contexts.outputIdentities);
        context.setSubgraphCalls(subgraphCalls);
        context.setSubgraphInvocation(contexts.subgraphInvocation);
        if (context instanceof JavaRunnerContextImpl) {
            ((JavaRunnerContextImpl) context)
                    .setContinuationContext(contexts.requireContinuationContext());
        } else if (context instanceof PythonRunnerContextImpl) {
            // A null reference after checkpoint recovery triggers replay of the Python action.
            ((PythonRunnerContextImpl) context).setPythonAwaitableRef(contexts.pythonAwaitableRef);
        }
        // A null binding clears the shared runner's durable context for this task.
        context.setDurableExecutionContext(durableContext);
        task.setRunnerContext(context);
    }

    /**
     * The sub-agent call a child action runs inside, or {@code null} for a top-level action. Set by
     * the operator when it dispatches a sub-agent call event; carried across a suspend/resume by
     * {@link #transferContexts}.
     */
    @Nullable
    RunnerContextImpl.ResourceScope getResourceScope(ActionTask actionTask) {
        return requireContexts(actionTask).resourceScope;
    }

    /** Reattaches the suspended execution's contexts to its scheduled successor. */
    void transferContexts(
            ActionTask fromTask,
            ActionTask toTask,
            ActionTaskContexts contexts,
            @Nullable RunnerContextImpl.DurableExecutionContext durableContext) {
        Preconditions.checkState(
                actionTaskContexts.putIfAbsent(toTask, contexts) == null,
                "Contexts already exist for action task");
        toTask.inheritLifecycleState(fromTask);
        if (fromTask.getRunnerContext() instanceof PythonRunnerContextImpl) {
            // Python creates the awaitable during invocation, after binding the task.
            contexts.pythonAwaitableRef =
                    ((PythonRunnerContextImpl) fromTask.getRunnerContext()).getPythonAwaitableRef();
        }
        if (durableContext != null) {
            durableExecManager.putDurableContext(toTask, durableContext);
        }
    }

    @Nullable
    ContinuationContext getContinuationContext(ActionTask actionTask) {
        return requireContexts(actionTask).continuationContext;
    }

    void putContinuationContext(ActionTask actionTask, ContinuationContext context) {
        requireContexts(actionTask).continuationContext = context;
    }

    boolean hasContinuationContext(ActionTask actionTask) {
        return getContinuationContext(actionTask) != null;
    }

    @Nullable
    String getPythonAwaitableRef(ActionTask actionTask) {
        return requireContexts(actionTask).pythonAwaitableRef;
    }

    void putPythonAwaitableRef(ActionTask actionTask, String ref) {
        requireContexts(actionTask).pythonAwaitableRef = ref;
    }

    /** Stops async workers without closing the runner context or waiting for thread cleanup. */
    void shutdownAsyncExecutor() {
        if (continuationActionExecutor != null) {
            continuationActionExecutor.shutdown();
        }
    }

    /** Closes the shared runner context and the continuation executor. */
    @Override
    public void close() throws Exception {
        subgraphCalls.clear();
        // Drain async callbacks before closing resources they may still be using. Close every
        // component even after a failure, preserving later failures as suppressed exceptions.
        Throwable firstFailure = null;
        if (continuationActionExecutor != null) {
            try {
                continuationActionExecutor.close();
            } catch (Throwable t) {
                firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
            }
        }
        if (runnerContext != null) {
            try {
                runnerContext.close();
            } catch (Throwable t) {
                firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
            } finally {
                runnerContext = null;
            }
        }
        if (firstFailure != null) {
            ExceptionUtils.rethrowException(firstFailure);
        }
    }
}
