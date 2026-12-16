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

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.event.MemoryEvent;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agents.runtime.async.ContinuationContext;
import org.apache.flink.agents.runtime.context.JavaRunnerContextImpl;
import org.apache.flink.agents.runtime.context.RunnerContextImpl;
import org.apache.flink.agents.runtime.context.RunnerContextImpl.ExecutionReportingContext;
import org.apache.flink.agents.runtime.memory.CachedMemoryStore;
import org.apache.flink.agents.runtime.memory.InteranlBaseLongTermMemory;
import org.apache.flink.agents.runtime.memory.MemoryObjectImpl;
import org.apache.flink.agents.runtime.memory.MemoryScope;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionContextLifecycle;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionLock;
import org.apache.flink.agents.runtime.python.context.PythonRunnerContextImpl;
import org.apache.flink.agents.runtime.subgraph.SubgraphCallManager;
import org.apache.flink.agents.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agents.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.agents.runtime.timer.TimerOperation;
import org.apache.flink.agents.runtime.utils.DeterministicIdAllocator;
import org.apache.flink.agents.runtime.utils.IdAllocatorSource;
import org.apache.flink.agents.runtime.utils.RuntimeIdentity;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.Preconditions;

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
 * <p>This manager holds a back-reference to the owning {@link ActionExecutionOperator} (so it can
 * restore the current Flink key while restoring a runner context) and to the {@link
 * DurableExecutionManager} (so {@link #restore} can resolve the durable-execution context without
 * threading it through as a parameter).
 */
class ActionTaskContextManager implements AutoCloseable {

    private final ActionExecutionOperator<?, ?> operator;
    private final DurableExecutionManager durableExecManager;
    private final TypeSerializer<Event> eventSerializer;

    private RunnerContextImpl runnerContext;
    private final SubgraphCallManager subgraphCalls = new SubgraphCallManager();

    private final Map<ActionTask, ActionTaskContexts> actionTaskContexts;

    private ContinuationActionExecutor continuationActionExecutor;

    ActionTaskContextManager(
            ActionExecutionOperator<?, ?> operator,
            DurableExecutionManager durableExecManager,
            int numAsyncThreads,
            TypeSerializer<Event> eventSerializer) {
        this(operator, durableExecManager, numAsyncThreads, () -> {}, null, eventSerializer);
    }

    ActionTaskContextManager(
            ActionExecutionOperator<?, ?> operator,
            DurableExecutionManager durableExecManager,
            int numAsyncThreads,
            Runnable asyncThreadCleanup,
            @Nullable ParallelExecutionLock parallelExecutionLock,
            TypeSerializer<Event> eventSerializer) {
        this.eventSerializer = eventSerializer;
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
                                operator.suspendParallelAction(task);
                            }

                            @Override
                            public void resume(Object key, ActionTask task) {
                                operator.resumeParallelAction(key, task);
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
    private static final class ActionTaskContexts {
        @Nullable private RunnerContextImpl.MemoryContext memoryContext;
        @Nullable private ContinuationContext continuationContext;
        @Nullable private String pythonAwaitableRef;
        @Nullable private RunnerContextImpl.ResourceScope resourceScope;
        @Nullable private IdAllocatorSource idAllocators;
        @Nullable private SubgraphInvocation<?> subgraphInvocation;
        private List<Event> pendingEvents = new ArrayList<>();
        private RuntimeIdentity.OutputIdentityAllocator outputIdentities;
        private List<TimerOperation> timerOperations = new ArrayList<>();
        @Nullable private ExecutionReportingContext executionReportingContext;
        @Nullable private String contextKey;

        /**
         * Whether the task currently owns an execution phase on the parallel engine, so a
         * suspend/resume pair cannot re-emit {@code onActionPrepared} for a phase already open.
         */
        private boolean lifecycleActive;
    }

    boolean isLifecycleActive(ActionTask actionTask) {
        return requireContexts(actionTask).lifecycleActive;
    }

    void setLifecycleActive(ActionTask actionTask, boolean active) {
        requireContexts(actionTask).lifecycleActive = active;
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
    void removeContexts(ActionTask actionTask) {
        Preconditions.checkState(
                actionTaskContexts.remove(actionTask) != null,
                "No contexts to remove for action task");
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
                                eventSerializer);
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

    /** Keeps the shared runner contexts on the same revision as the operator's action matcher. */
    void updateRootPlan(AgentPlan plan, @Nullable PythonRunnerContextImpl pythonRunnerContext) {
        if (runnerContext != null) {
            runnerContext.updateRootPlan(plan);
        }
        if (pythonRunnerContext != null) {
            pythonRunnerContext.updateRootPlan(plan);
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
     * </ol>
     *
     * @param actionTask the task to be set up before execution.
     * @param contextKey the textual key shared by LTM isolation and framework observation events.
     * @param agentPlan the agent plan.
     * @param resourceCache the resource cache.
     * @param metricGroup the agent metric group.
     * @param jobIdentifier the job identifier.
     * @param mailboxThreadChecker hook used to assert mailbox-thread access from runner contexts.
     * @param sensoryMemState keyed map state backing sensory memory.
     * @param shortTermMemState keyed map state backing short-term memory.
     * @param pythonRunnerContext the Python runner context, or {@code null} when no Python runtime
     *     is initialized.
     */
    void createAndSetRunnerContext(
            ActionTask actionTask,
            String contextKey,
            AgentPlan agentPlan,
            ResourceCache resourceCache,
            FlinkAgentsMetricGroupImpl metricGroup,
            String jobIdentifier,
            Runnable mailboxThreadChecker,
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
            // Eager, though the per-target counters inside it are not: transferContexts reads this
            // reference back off the runner context, so a lazily built source would hand a
            // successor task a null.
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

        RunnerContextImpl.MemoryContext memoryContext = getMemoryContext(actionTask);
        if (memoryContext == null) {
            memoryContext =
                    new RunnerContextImpl.MemoryContext(
                            new CachedMemoryStore(sensoryMemState),
                            new CachedMemoryStore(shortTermMemState));
            putMemoryContext(actionTask, memoryContext);
        }

        requireContexts(actionTask).contextKey = contextKey;
        context.switchActionContext(
                actionTask.action.getName(),
                memoryContext,
                requireContexts(actionTask).pendingEvents,
                actionTask.getKey(),
                contextKey,
                actionTask.getObservationId(),
                MemoryEvent.isMemoryType(actionTask.event.getType()),
                getOrCreateExecutionReportingContext(actionTask, executionReportingContextFactory));
        // Applied on every switch (possibly null): the shared context must not inherit the scope
        // of whichever task was wired on previously.
        context.setResourceScope(getResourceScope(actionTask));
        context.setTimerOperations(taskContexts.timerOperations);
        context.setIdAllocatorSource(taskContexts.idAllocators);
        context.setOutputIdentities(taskContexts.outputIdentities);
        context.setSubgraphCalls(subgraphCalls);
        context.setSubgraphInvocation(taskContexts.subgraphInvocation);

        if (context instanceof JavaRunnerContextImpl) {
            ContinuationContext continuationContext;
            if (this.hasContinuationContext(actionTask)) {
                // action task for async execution action, should retrieve intermediate results
                // from map.
                continuationContext = this.getContinuationContext(actionTask);
            } else {
                continuationContext = new ContinuationContext();
                putContinuationContext(actionTask, continuationContext);
            }
            ((JavaRunnerContextImpl) context).setContinuationContext(continuationContext);
        }
        if (context instanceof PythonRunnerContextImpl) {
            // Get the awaitable ref from the transient map. After checkpoint restore, this will
            // be null, signaling that the awaitable was lost and needs re-execution.
            String awaitableRef = this.getPythonAwaitableRef(actionTask);
            ((PythonRunnerContextImpl) context).setPythonAwaitableRef(awaitableRef);
        }
        actionTask.setRunnerContext(context);
    }

    /**
     * Restores the shared runner context to the already-pinned contexts of a task, first
     * re-establishing its Flink key. Also invoked (as the async executor's restorer) after a worker
     * re-acquires the lock. Deliberately does not create missing contexts: a missing mapping means
     * the task was not prepared correctly or its transient execution context was lost.
     */
    public void restore(Object key, ActionTask actionTask) {
        operator.setCurrentKey(key);
        RunnerContextImpl.MemoryContext memoryContext =
                Preconditions.checkNotNull(
                        getMemoryContext(actionTask), "Missing memory context for action task");
        ContinuationContext continuationContext = getContinuationContext(actionTask);
        RunnerContextImpl context =
                Preconditions.checkNotNull(
                        actionTask.getRunnerContext(), "Missing runner context for action task");

        context.switchActionContext(
                actionTask.action.getName(),
                memoryContext,
                requireContexts(actionTask).pendingEvents,
                actionTask.getKey(),
                requireContexts(actionTask).contextKey,
                actionTask.getObservationId(),
                MemoryEvent.isMemoryType(actionTask.event.getType()),
                requireContexts(actionTask).executionReportingContext);
        context.setResourceScope(getResourceScope(actionTask));
        context.setTimerOperations(requireContexts(actionTask).timerOperations);
        context.setIdAllocatorSource(requireContexts(actionTask).idAllocators);
        context.setOutputIdentities(requireContexts(actionTask).outputIdentities);
        context.setSubgraphCalls(subgraphCalls);
        context.setSubgraphInvocation(requireContexts(actionTask).subgraphInvocation);
        if (context instanceof JavaRunnerContextImpl) {
            Preconditions.checkNotNull(
                    continuationContext, "Missing continuation context for Java action task");
            ((JavaRunnerContextImpl) context).setContinuationContext(continuationContext);
        }

        RunnerContextImpl.DurableExecutionContext durableContext =
                durableExecManager.getDurableContext(actionTask);
        if (durableContext == null) {
            context.clearDurableExecutionContext();
        } else {
            context.setDurableExecutionContext(durableContext);
        }
        actionTask.setRunnerContext(context);
        // Last, because the hook captures the context just bound: an engine whose actions never
        // yield needs the dispatcher to start a call's graph before the caller waits for it.
        operator.installParallelSubgraphBootstrap(actionTask);
    }

    private void putMemoryContext(
            ActionTask actionTask, RunnerContextImpl.MemoryContext memoryContext) {
        requireContexts(actionTask).memoryContext = memoryContext;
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

    void setResourceScope(ActionTask actionTask, RunnerContextImpl.ResourceScope scope) {
        requireContexts(actionTask).resourceScope = scope;
    }

    @Nullable
    private RunnerContextImpl.MemoryContext getMemoryContext(ActionTask actionTask) {
        return requireContexts(actionTask).memoryContext;
    }

    /**
     * Transfers per-task contexts from a finishing action task to the action task it generated.
     *
     * <p>Always transfers the memory context. For Java tasks, transfers the continuation context.
     * For Python tasks, transfers the awaitable reference when present.
     *
     * @param fromTask the finishing task whose contexts should be transferred.
     * @param toTask the newly generated task that will inherit the contexts.
     * @param durableExecManager used to copy the durable-execution context entry, if any.
     */
    void transferContexts(
            ActionTask fromTask, ActionTask toTask, DurableExecutionManager durableExecManager) {
        createContexts(toTask);
        putMemoryContext(toTask, fromTask.getRunnerContext().getMemoryContext());
        toTask.inheritLifecycleState(fromTask);
        // Share the finishing task's live buffer, which is sourced from its runner context and
        // outlives the removed contexts, so events emitted before a suspend survive into the
        // generated task.
        requireContexts(toTask).pendingEvents = fromTask.getRunnerContext().getPendingEvents();
        requireContexts(toTask).timerOperations = fromTask.getRunnerContext().getTimerOperations();
        // Retain the parent Action context and listeners for reports emitted after suspension.
        requireContexts(toTask).executionReportingContext =
                fromTask.getRunnerContext().getExecutionReportingContext();
        // Read off the runner context, not off fromTask's own record: the operator removes the
        // finishing task's contexts before this runs. The counters are carried over rather than
        // rebuilt — rebuilding from the successor's facts would change the digest and the ordinals.
        requireContexts(toTask).idAllocators = fromTask.getRunnerContext().getIdAllocatorSource();
        requireContexts(toTask).outputIdentities =
                fromTask.getRunnerContext().getOutputIdentities();
        requireContexts(toTask).subgraphInvocation =
                fromTask.getRunnerContext().getSubgraphInvocation();
        RunnerContextImpl.DurableExecutionContext durableContext =
                fromTask.getRunnerContext().getDurableExecutionContext();
        if (durableContext != null) {
            durableExecManager.putDurableContext(toTask, durableContext);
        }
        // The fromTask's contexts record was already removed by the operator before this
        // transfer; read the scope off the runner context (still wired to the fromTask) instead.
        RunnerContextImpl.ResourceScope resourceScope =
                fromTask.getRunnerContext().getResourceScope();
        if (resourceScope != null) {
            setResourceScope(toTask, resourceScope);
        }
        if (fromTask.getRunnerContext() instanceof JavaRunnerContextImpl) {
            this.putContinuationContext(
                    toTask,
                    ((JavaRunnerContextImpl) fromTask.getRunnerContext()).getContinuationContext());
        }
        if (fromTask.getRunnerContext() instanceof PythonRunnerContextImpl) {
            String awaitableRef =
                    ((PythonRunnerContextImpl) fromTask.getRunnerContext()).getPythonAwaitableRef();
            if (awaitableRef != null) {
                this.putPythonAwaitableRef(toTask, awaitableRef);
            }
        }
    }

    @Nullable
    private ExecutionReportingContext getOrCreateExecutionReportingContext(
            ActionTask actionTask,
            @Nullable
                    Function<ActionTask, ExecutionReportingContext>
                            executionReportingContextFactory) {
        if (executionReportingContextFactory == null) {
            return null;
        }
        ActionTaskContexts contexts = requireContexts(actionTask);
        if (contexts.executionReportingContext == null) {
            contexts.executionReportingContext = executionReportingContextFactory.apply(actionTask);
        }
        return contexts.executionReportingContext;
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
