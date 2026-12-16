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
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.context.TimerMode;
import org.apache.flink.agents.api.event.AgentRunBeginEvent;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.subagent.SubagentSetup;
import org.apache.flink.agents.api.trace.TraceContext;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agents.plan.subagent.InternalSubagentPlans;
import org.apache.flink.agents.plan.utils.CancellationUtils;
import org.apache.flink.agents.runtime.JavaMCPResourceDiscovery;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.ActionStateKeyEncoder;
import org.apache.flink.agents.runtime.actionstate.ActionStateStore;
import org.apache.flink.agents.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agents.runtime.async.ContinuationContext;
import org.apache.flink.agents.runtime.condition.ActionMatcher;
import org.apache.flink.agents.runtime.context.RunnerContextImpl;
import org.apache.flink.agents.runtime.context.RunnerContextImpl.ExecutionReportingContext;
import org.apache.flink.agents.runtime.lifecycle.ComponentExecutionListener;
import org.apache.flink.agents.runtime.lifecycle.PythonTaskLifecycleListener;
import org.apache.flink.agents.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agents.runtime.memory.Mem0LongTermMemory;
import org.apache.flink.agents.runtime.memory.MemoryEventBuilder;
import org.apache.flink.agents.runtime.memory.MemoryObjectImpl;
import org.apache.flink.agents.runtime.memory.MemoryUpdateReplayer;
import org.apache.flink.agents.runtime.metrics.BuiltInMetrics;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionCoordinator;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionLock;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionTask;
import org.apache.flink.agents.runtime.operator.planupdate.PlanUpdateEvent;
import org.apache.flink.agents.runtime.python.operator.PythonActionTask;
import org.apache.flink.agents.runtime.python.resource.PythonRuntimeResource;
import org.apache.flink.agents.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agents.runtime.subagent.InternalSubagentSetup;
import org.apache.flink.agents.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agents.runtime.subgraph.SubgraphFailureEvent;
import org.apache.flink.agents.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.agents.runtime.timer.GuardedProcessingTimeService;
import org.apache.flink.agents.runtime.timer.TimerOperation;
import org.apache.flink.agents.runtime.trace.TraceTaskLifecycleListener;
import org.apache.flink.agents.runtime.tracelog.TraceLogWriter;
import org.apache.flink.agents.runtime.utils.EventUtil;
import org.apache.flink.agents.runtime.utils.RuntimeIdentity;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.api.common.operators.MailboxExecutor;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.api.common.typeutils.base.StringSerializer;
import org.apache.flink.runtime.checkpoint.CheckpointOptions;
import org.apache.flink.runtime.operators.coordination.OperatorEvent;
import org.apache.flink.runtime.operators.coordination.OperatorEventGateway;
import org.apache.flink.runtime.state.CheckpointStreamFactory;
import org.apache.flink.runtime.state.KeyGroupRange;
import org.apache.flink.runtime.state.StateInitializationContext;
import org.apache.flink.runtime.state.StateSnapshotContext;
import org.apache.flink.streaming.api.TimeDomain;
import org.apache.flink.streaming.api.graph.StreamConfig;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.api.operators.BoundedOneInput;
import org.apache.flink.streaming.api.operators.ChainingStrategy;
import org.apache.flink.streaming.api.operators.InternalTimer;
import org.apache.flink.streaming.api.operators.InternalTimerService;
import org.apache.flink.streaming.api.operators.OneInputStreamOperator;
import org.apache.flink.streaming.api.operators.OperatorSnapshotFutures;
import org.apache.flink.streaming.api.operators.Output;
import org.apache.flink.streaming.api.operators.Triggerable;
import org.apache.flink.streaming.api.operators.sorted.state.BatchExecutionKeyedStateBackend;
import org.apache.flink.streaming.api.watermark.Watermark;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.runtime.tasks.ProcessingTimeService;
import org.apache.flink.streaming.runtime.tasks.StreamTask;
import org.apache.flink.streaming.runtime.tasks.mailbox.MailboxExecutorImpl;
import org.apache.flink.streaming.runtime.tasks.mailbox.MailboxProcessor;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.FlinkRuntimeException;
import org.apache.flink.util.function.ThrowingRunnable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;

import static org.apache.flink.agents.api.configuration.AgentConfigOptions.JOB_IDENTIFIER;
import static org.apache.flink.agents.plan.actions.Utils.requiredVersions;
import static org.apache.flink.agents.plan.actions.Utils.supportAsync;
import static org.apache.flink.util.Preconditions.checkArgument;
import static org.apache.flink.util.Preconditions.checkNotNull;
import static org.apache.flink.util.Preconditions.checkState;

/**
 * An operator that executes the actions defined in the agent. Upon receiving data from the
 * upstream, it first wraps the data into an {@link InputEvent}. It then invokes the corresponding
 * action that is interested in the {@link InputEvent}, and collects the output event produced by
 * the action.
 *
 * <p>For events of type {@link OutputEvent}, the data contained in the event is sent downstream.
 * For all other event types, the process is repeated: the event triggers the corresponding action,
 * and the resulting output event is collected for further processing.
 */
public class ActionExecutionOperator<IN, OUT> extends AbstractStreamOperator<OUT>
        implements OneInputStreamOperator<IN, OUT>, BoundedOneInput, Triggerable<Object, String> {

    private static final long serialVersionUID = 1L;
    private static final String AGENT_RUN_BEGIN_ACTION_NAME = "agent_run_begin_action";

    private static final Logger LOG = LoggerFactory.getLogger(ActionExecutionOperator.class);

    /** Idle time after which a surplus parallel-execution worker thread retires (min pool is 1). */
    private static final long WORKER_IDLE_TIMEOUT_MS = 60_000L;

    private static final String INTERNAL_NOOP_INPUT_ACTION_NAME =
            "__flink_agents_internal_noop_input_action";

    private static final Action INTERNAL_NOOP_INPUT_ACTION = createInternalNoopInputAction();

    private static Action createInternalNoopInputAction() {
        try {
            return new Action(
                    INTERNAL_NOOP_INPUT_ACTION_NAME,
                    new JavaFunction(
                            InternalNoopInputAction.class,
                            "run",
                            new Class<?>[] {Event.class, RunnerContext.class}),
                    Collections.singletonList(InputEvent.EVENT_TYPE));
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static boolean isInternalNoopInputAction(Action action) {
        return INTERNAL_NOOP_INPUT_ACTION_NAME.equals(action.getName());
    }

    public static final class InternalNoopInputAction {
        public static void run(Event event, RunnerContext ctx) {}

        private InternalNoopInputAction() {}
    }

    @VisibleForTesting
    static boolean shouldEnableParallelExecutionWithoutCoroutine(
            AgentPlan agentPlan, boolean continuationSupported) {
        return !continuationSupported
                && agentPlan.getConfig().get(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED)
                && agentPlan.getActions().values().stream()
                        .allMatch(action -> action.getExec() instanceof JavaFunction)
                && (pythonOwnedResourceNames(agentPlan).isEmpty() || supportAsync());
    }

    /**
     * Rejects a child plan this engine cannot run: a worker cannot execute a Python action at all,
     * and a Python-owned resource needs the cross-language async support {@link
     * #shouldEnableParallelExecutionWithoutCoroutine} screens only the root plan for.
     */
    @VisibleForTesting
    static void checkChildPlansRunOnParallelEngine(AgentPlan agentPlan) {
        for (Map<String, ResourceProvider> providersByName :
                agentPlan.getResourceProviders().values()) {
            for (ResourceProvider provider : providersByName.values()) {
                Optional<AgentPlan> child = InternalSubagentPlans.plan(provider);
                if (!child.isPresent()) {
                    continue;
                }
                for (Action action : child.get().getActions().values()) {
                    checkState(
                            action.getExec() instanceof JavaFunction,
                            "The parallel execution engine runs an internal sub-agent's child"
                                    + " actions on workers that cannot execute Python, but action"
                                    + " %s of scope %s is not a Java action. Run this agent on JDK"
                                    + " 21, or remove that action from the scope.",
                            action.getName(),
                            provider.getName());
                }
                List<String> pythonResources = pythonOwnedResourceNames(child.get());
                checkState(
                        pythonResources.isEmpty() || supportAsync(),
                        "The parallel execution engine calls an internal sub-agent's Python-owned"
                                + " resource across languages, but scope %s declares %s and this"
                                + " Flink version cannot execute such a call asynchronously."
                                + " Upgrade Flink past %s, or remove that resource from the scope.",
                        provider.getName(),
                        pythonResources,
                        requiredVersions);
                // The plan tree is a DAG because cycles are rejected at compile time.
                checkChildPlansRunOnParallelEngine(child.get());
            }
        }
    }

    /** Names of the resources this plan declares that the Python runtime constructs. */
    private static List<String> pythonOwnedResourceNames(AgentPlan agentPlan) {
        return agentPlan.getResourceProviders().values().stream()
                .flatMap(providersByName -> providersByName.values().stream())
                .filter(ResourceProvider::isPythonOwned)
                .map(ResourceProvider::getName)
                .collect(Collectors.toList());
    }

    private AgentPlan agentPlan;

    private transient SubtaskPlanUpdateHandler planUpdateHandler;

    private transient ResourceCache resourceCache;

    private transient PythonBridgeManager pythonBridge;

    private transient FlinkAgentsMetricGroupImpl metricGroup;

    private transient BuiltInMetrics builtInMetrics;

    private final transient MailboxExecutor mailboxExecutor;

    private transient ActionTaskContextManager contextManager;

    private transient boolean parallelExecutionWithoutCoroutineEnabled;

    @Nullable private transient ParallelExecutionLock parallelExecutionLock;

    @Nullable private transient ParallelExecutionCoordinator executionCoordinator;

    /**
     * Number of admitted input records not yet retired, including pending inputs for busy keys,
     * compared against {@link #maxInFlightInputRecords} to apply input backpressure. Maintained on
     * the mailbox thread and rebuilt from the recovered processing keys and pending input events.
     */
    private transient int inFlightInputRecords;

    /**
     * Configured cap on concurrently processed input records; see {@link #inFlightInputRecords}.
     */
    private int maxInFlightInputRecords;

    /**
     * Active agent runs, keyed by business key. An entry is added when a run starts and removed
     * when all its Actions and current-run timers have finished. It remains present while the run
     * waits for a timer, so subsequent inputs with the same key stay queued.
     *
     * <p>Each entry also holds the processing-start order used to prioritize continuation-based
     * asynchronous execution.
     */
    private transient Map<Object, ActiveRun> activeRuns;

    /** Next record index to assign; see {@link #activeRuns}. */
    private transient long nextRecordIndex;

    // Long-term memory backed by Mem0; non-null only when LongTermMemoryOptions.Mem0 is configured.
    private transient Mem0LongTermMemory ltm;

    // We need to check whether the current thread is the mailbox thread using the mailbox
    // processor.
    // TODO: This is a temporary workaround. In the future, we should add an interface in
    // MailboxExecutor to check whether a thread is a mailbox thread, rather than using reflection
    // to obtain the MailboxProcessor instance and make the determination.
    private transient MailboxProcessor mailboxProcessor;

    private final transient EventRouter<IN, OUT> eventRouter;

    private final transient TraceLogWriter traceLogWriter;

    private final transient DurableExecutionManager durableExecManager;

    // Derives root-event business-key identities directly from the operator's own keyed-state
    // serializer, independent of whether durable execution (and so an ActionStateStore) is
    // configured, so every root event gets a stable occurrence identity regardless.
    private transient ActionStateKeyEncoder occurrenceIdentityKeyEncoder;

    private transient OperatorStateManager stateManager;

    private transient InternalTimerService<String> timerService;

    /** Watermark whose timers have fired but whose triggered runs may still be executing. */
    private transient Watermark pendingTimerWatermark;

    /** Root Event IDs of unfinished runs triggered while processing the pending watermark. */
    private final Set<String> watermarkTimerEvents = new LinkedHashSet<>();

    private transient boolean processingWatermarks;
    private transient boolean eventTimersNeedCheck;
    private transient boolean eventTimerCheckScheduled;

    private final Set<Object> recoveringTimerKeys = new LinkedHashSet<>();

    private transient TypeSerializer<Event> eventSerializer;

    private transient boolean usesBatchExecutionKeyedStateBackend;

    // Each job can only have one identifier and this identifier must be consistent across restarts.
    // We cannot use job id as the identifier here because user may change job id by
    // creating a savepoint, stop the job and then resume from savepoint.
    // We use this identifier to control the visibility for long-term memory.
    // Inspired by Apache Paimon.
    private transient String jobIdentifier;

    private final boolean inputIsJava;
    private final boolean pythonKeyIsPickled;
    private final boolean agentRunBeginEventEnabled;

    // Listeners for input processing and Action progress.
    private transient List<TaskLifecycleListener> taskLifecycleListeners = new ArrayList<>();

    // Listeners for calls made within an Action, attached to each Action's context.
    private transient List<ComponentExecutionListener> componentExecutionListeners =
            new ArrayList<>();

    /**
     * Creates an agent operator.
     *
     * @param declaredOutputType the output type declared on this operator, or {@code null} if none
     *     was declared. See {@link EventRouter} for how it applies to Java and Python pipelines.
     */
    public ActionExecutionOperator(
            AgentPlan agentPlan,
            Boolean inputIsJava,
            boolean pythonKeyIsPickled,
            ProcessingTimeService processingTimeService,
            MailboxExecutor mailboxExecutor,
            ActionStateStore actionStateStore,
            @Nullable TypeInformation<?> declaredOutputType) {
        this.agentPlan = agentPlan;
        this.processingTimeService =
                new GuardedProcessingTimeService(
                        processingTimeService,
                        (callback, timestamp) -> {
                            if (parallelExecutionWithoutCoroutineEnabled) {
                                runWithParallelExecutionLock(
                                        () -> callback.onProcessingTime(timestamp));
                            } else {
                                callback.onProcessingTime(timestamp);
                            }
                        });
        this.mailboxExecutor = mailboxExecutor;
        this.inputIsJava = inputIsJava;
        this.pythonKeyIsPickled = pythonKeyIsPickled;
        this.traceLogWriter = TraceLogWriter.create(agentPlan);
        this.eventRouter =
                new EventRouter<>(agentPlan, inputIsJava, traceLogWriter, declaredOutputType);
        this.durableExecManager = new DurableExecutionManager(actionStateStore);
        this.agentRunBeginEventEnabled =
                Boolean.TRUE.equals(
                        agentPlan.getConfig().get(AgentExecutionOptions.AGENT_RUN_BEGIN_EVENT));
        OperatorUtils.setChainStrategy(this, ChainingStrategy.ALWAYS);
    }

    @Override
    public void setup(
            StreamTask<?, ?> containingTask,
            StreamConfig config,
            Output<StreamRecord<OUT>> output) {
        super.setup(containingTask, config, output);
        pythonBridge = new PythonBridgeManager();
        planUpdateHandler =
                new SubtaskPlanUpdateHandler(
                        getRuntimeContext().getTaskInfo().getIndexOfThisSubtask(),
                        this::usesCurrentExecutionEngine,
                        pythonBridge::requiresPythonActionExecutor,
                        this::installPlan,
                        this::processPendingWatermarks);
    }

    @Override
    public void open() throws Exception {
        super.open();

        usesBatchExecutionKeyedStateBackend =
                getKeyedStateBackend() instanceof BatchExecutionKeyedStateBackend;

        eventSerializer =
                TypeInformation.of(Event.class)
                        .createSerializer(getExecutionConfig().getSerializerConfig());

        stateManager.initializeKeyedStates(getRuntimeContext(), agentPlan.getConfig());
        stateManager.initializeOperatorStates(getOperatorStateBackend(), getInputKeySerializer());
        timerService = getInternalTimerService("timers", StringSerializer.INSTANCE, this);

        // ResourceCache constructs its own long-lived ResourceContextImpl internally; on
        // close() the cache cascades close to it and to the cached SkillManager, covering
        // Flink failover when the JVM does not exit. The user-code class loader is threaded
        // down so classpath: skill sources resolve against the Flink user JAR regardless of
        // which thread (mailbox / Python interpreter / async pool) later triggers the lazy
        // SkillManager construction.
        resourceCache =
                new ResourceCache(
                        agentPlan.getResourceProviders(),
                        getRuntimeContext().getUserCodeClassLoader(),
                        pythonBridge::getPythonInterpreterManager,
                        agentPlan.getConfig());
        JavaMCPResourceDiscovery.discoverJavaMCPResources(
                agentPlan.getResourceProviders(), resourceCache);

        metricGroup = new FlinkAgentsMetricGroupImpl(getMetricGroup());
        builtInMetrics =
                new BuiltInMetrics(
                        metricGroup,
                        agentPlan,
                        toolName -> resourceCache.hasResource(toolName, ResourceType.TOOL));

        eventRouter.open(builtInMetrics);

        int maxParallelism = getRuntimeContext().getTaskInfo().getMaxNumberOfParallelSubtasks();
        occurrenceIdentityKeyEncoder =
                new ActionStateKeyEncoder(maxParallelism, getInputKeySerializer());
        durableExecManager.maybeInitActionStateStore(
                agentPlan.getConfig(), maxParallelism, getInputKeySerializer());
        durableExecManager.initRecoveryMarkerState(getOperatorStateBackend());
        durableExecManager.initializeKeyedStates(getRuntimeContext());

        int numAsyncThreads = agentPlan.getConfig().get(AgentExecutionOptions.NUM_ASYNC_THREADS);
        checkArgument(
                numAsyncThreads > 0,
                "%s must be positive, but was %s",
                AgentExecutionOptions.NUM_ASYNC_THREADS.getKey(),
                numAsyncThreads);

        maxInFlightInputRecords =
                agentPlan.getConfig().get(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS);
        checkArgument(
                maxInFlightInputRecords > 0,
                "%s must be positive, but was %s",
                AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS.getKey(),
                maxInFlightInputRecords);
        activeRuns = new HashMap<>();

        parallelExecutionWithoutCoroutineEnabled =
                shouldEnableParallelExecutionWithoutCoroutine(
                        agentPlan, ContinuationActionExecutor.isContinuationSupported());
        if (parallelExecutionWithoutCoroutineEnabled) {
            checkChildPlansRunOnParallelEngine(agentPlan);
            parallelExecutionLock = new ParallelExecutionLock();
        } else {
            // JDK21 cooperative-continuation path: there is no worker pool and no lock. All
            // engine-shared sections (waitInFlightEventsFinished) must guard on the null lock.
            parallelExecutionLock = null;
        }

        // init PythonActionExecutor and PythonResourceAdapter
        // On the parallel engine the execution invariant is "holds the ParallelExecutionLock",
        // not "is the physical mailbox thread".
        pythonBridge.open(
                agentPlan,
                resourceCache,
                getExecutionConfig(),
                getRuntimeContext().getDistributedCache(),
                getContainingTask().getEnvironment().getTaskManagerInfo().getTmpDirectories(),
                getRuntimeContext().getJobInfo().getJobId(),
                metricGroup,
                parallelExecutionWithoutCoroutineEnabled
                        ? parallelExecutionLock::checkReentrant
                        : this::checkMailboxThread,
                jobIdentifier,
                getRuntimeContext().getUserCodeClassLoader(),
                eventSerializer);

        if (parallelExecutionWithoutCoroutineEnabled) {
            executionCoordinator =
                    new ParallelExecutionCoordinator(
                            parallelExecutionLock,
                            mailboxExecutor::execute,
                            Work::new,
                            pythonBridge::releaseCurrentThreadInterpreter,
                            ParallelExecutionCoordinator.workerCeiling(numAsyncThreads),
                            WORKER_IDLE_TIMEOUT_MS);
        }

        // Capture the wired Mem0 long-term memory, if any, so it can be plumbed into the Java
        // runner context created by ActionTaskContextManager.
        ltm = pythonBridge.getLongTermMemory();

        if (taskLifecycleListeners == null) {
            taskLifecycleListeners = new ArrayList<>();
        }
        if (componentExecutionListeners == null) {
            componentExecutionListeners = new ArrayList<>();
        }

        registerBuiltInLifecycleListeners();
        registerSubagentSetups();

        // The continuation executor only borrows the lock on the worker-pool path; on every other
        // path it is null so executeAsync keeps its synchronous fallback.
        contextManager =
                new ActionTaskContextManager(
                        this,
                        durableExecManager,
                        numAsyncThreads,
                        pythonBridge::releaseCurrentThreadInterpreter,
                        parallelExecutionLock,
                        eventSerializer);

        mailboxProcessor = getMailboxProcessor();

        traceLogWriter.open(getRuntimeContext(), builtInMetrics);

        // Initialize user event listeners from configuration
        eventRouter.initEventListeners(getRuntimeContext());

        // Since an operator restart may change the key range it manages due to changes in
        // parallelism,
        // and {@link tryProcessActionTaskForKey} mails might be lost,
        // it is necessary to reprocess all keys to ensure correctness.
        if (parallelExecutionWithoutCoroutineEnabled) {
            runWithParallelExecutionLock(this::tryResumeProcessActionTasks);
        } else {
            tryResumeProcessActionTasks();
        }
    }

    void enablePlanUpdates() {
        planUpdateHandler.enableUpdates();
    }

    void handleOperatorEvent(OperatorEvent event, OperatorEventGateway gateway) {
        checkArgument(
                event instanceof PlanUpdateEvent,
                "Unexpected operator event %s",
                event.getClass().getName());
        final ThrowingRunnable<Exception> handle =
                () ->
                        planUpdateHandler.handleEvent(
                                (PlanUpdateEvent) event,
                                agentPlan,
                                pythonBridge.getPythonActionExecutor(),
                                gateway);
        try {
            if (parallelExecutionWithoutCoroutineEnabled) {
                runWithParallelExecutionLock(handle);
            } else {
                handle.run();
            }
        } catch (Exception error) {
            throw new FlinkRuntimeException("AgentPlan update failed.", error);
        }
    }

    private boolean usesCurrentExecutionEngine(AgentPlan plan) {
        return parallelExecutionWithoutCoroutineEnabled
                == shouldEnableParallelExecutionWithoutCoroutine(
                        plan, ContinuationActionExecutor.isContinuationSupported());
    }

    private void installPlan(AgentPlan plan, ActionMatcher matcher) {
        agentPlan = plan;
        eventRouter.updateActions(matcher);
        // Restore installs the plan before open() creates the runner contexts.
        if (contextManager != null) {
            contextManager.updateRootPlan(plan, pythonBridge.getPythonRunnerContext());
        }
    }

    @Override
    public void processWatermark(Watermark mark) throws Exception {
        while (planUpdateHandler.isWaitingForCommit()) {
            mailboxExecutor.yield();
        }
        if (parallelExecutionWithoutCoroutineEnabled) {
            runWithParallelExecutionLock(() -> processWatermarkInternal(mark));
        } else {
            processWatermarkInternal(mark);
        }
    }

    private void processWatermarkInternal(Watermark mark) throws Exception {
        eventRouter.getKeySegmentQueue().addWatermark(mark);
        processPendingWatermarks();
    }

    /** Advances event time after earlier inputs finish, then waits for the triggered runs. */
    private void processPendingWatermarks() throws Exception {
        if (processingWatermarks || planUpdateHandler.isWaitingForCommit()) {
            return;
        }
        Object previousKey = getCurrentKey();
        processingWatermarks = true;
        try {
            while (true) {
                // Newly registered timers can already be due, even without another watermark.
                if (eventTimersNeedCheck) {
                    eventTimersNeedCheck = false;
                    timeServiceManager.advanceWatermark(
                            new Watermark(timerService.currentWatermark()));
                }
                if (pendingTimerWatermark != null) {
                    if (!watermarkTimerEvents.isEmpty()) {
                        return;
                    }
                    output.emitWatermark(pendingTimerWatermark);
                    pendingTimerWatermark = null;
                }
                Watermark next = eventRouter.pollEligibleWatermark();
                if (next == null) {
                    return;
                }
                pendingTimerWatermark = next;
                timeServiceManager.advanceWatermark(next);
            }
        } finally {
            if (previousKey != null) {
                setCurrentKey(previousKey);
            }
            processingWatermarks = false;
        }
    }

    private void scheduleEventTimerCheck() {
        eventTimersNeedCheck = true;
        if (!eventTimerCheckScheduled) {
            eventTimerCheckScheduled = true;
            mailboxExecutor.execute(
                    () -> {
                        if (parallelExecutionWithoutCoroutineEnabled) {
                            runWithParallelExecutionLock(this::checkDueEventTimers);
                        } else {
                            checkDueEventTimers();
                        }
                    },
                    "check due event-time timers");
        }
    }

    private void checkDueEventTimers() throws Exception {
        eventTimerCheckScheduled = false;
        processPendingWatermarks();
    }

    /**
     * On the JDK11 parallel engine, overridden to skip the framework's pre-{@link #processElement}
     * key switch: the framework performs it on the mailbox thread but <em>outside</em> our mailbox
     * lock, and a coordinator worker may be executing an action under the lock with a different
     * current key that an off-lock switch would corrupt. On that engine we re-establish the
     * record's key under the lock inside {@link #processElement}. On the normal engine there are no
     * such workers, so we defer to the framework's switch. ({@link
     * org.apache.flink.streaming.api.operators.Input#setKeyContextElement} default-delegates here,
     * so this covers the one-input path.)
     */
    @Override
    @SuppressWarnings("rawtypes")
    public void setKeyContextElement1(StreamRecord record) throws Exception {
        if (!parallelExecutionWithoutCoroutineEnabled) {
            super.setKeyContextElement1(record);
        }
    }

    @Override
    public void processElement(StreamRecord<IN> record) throws Exception {
        if (parallelExecutionWithoutCoroutineEnabled) {
            runWithParallelExecutionLock(
                    () -> {
                        // Soft backpressure BEFORE establishing the key: yields may change the
                        // current key, so the record's key is set after the last yield. Release
                        // around yield (non-reentrant lock); re-acquire in finally for the outer
                        // release.
                        while (inFlightInputRecords >= maxInFlightInputRecords
                                || planUpdateHandler.isWaitingForCommit()) {
                            parallelExecutionLock.release();
                            try {
                                mailboxExecutor.yield();
                            } finally {
                                parallelExecutionLock.acquireByMain();
                            }
                        }
                        super.setKeyContextElement1(record);
                        processElementInternal(record);
                    });
        } else {
            // Mails run while yielding can change the current key, so set the record's key
            // after the last yield.
            while (inFlightInputRecords >= maxInFlightInputRecords
                    || planUpdateHandler.isWaitingForCommit()) {
                mailboxExecutor.yield();
            }
            super.setKeyContextElement1(record);
            processElementInternal(record);
        }
        // Drain only after releasing the parallel engine's lock: workers need it to
        // complete Actions, and waitInFlightEventsFinished acquires it itself.
        waitForCurrentInputInBatchMode();
    }

    private void processElementInternal(StreamRecord<IN> record) throws Exception {
        IN input = record.getValue();
        LOG.debug("Receive an element {}", input);

        // wrap to InputEvent first
        Event inputEvent =
                eventRouter.wrapToInputEvent(input, pythonBridge.getPythonActionExecutor());
        if (record.hasTimestamp()) {
            inputEvent.setSourceTimestamp(record.getTimestamp());
        }
        admitRunEvent(inputEvent);
    }

    private void admitRunEvent(Event inputEvent) throws Exception {
        // Each admitted Event consumes in-flight budget until its run finishes, including timer
        // Events and Events queued behind an active run for the same key.
        inFlightInputRecords++;
        builtInMetrics.markInputEventReceived(inputEvent);

        Object key = getCurrentKey();
        try {
            eventRouter.getKeySegmentQueue().addKeyToLastSegment(key);

            // A run stays active while waiting for timers or its completion mail, even if no
            // Action tasks remain.
            boolean currentKeyBusy = activeRuns.containsKey(key);
            if (currentKeyBusy) {
                // Queue the incoming Event until the current run for this key finishes.
                enqueuePendingInputEvent(inputEvent);
                return;
            }
        } catch (Exception e) {
            builtInMetrics.markInputEventFailed(inputEvent);
            throw e;
        }

        // Otherwise, the new event is processed immediately. Its failures are attributed to the
        // input run created by processInputEvent.
        processInputEvent(key, inputEvent);
    }

    /**
     * Completes the current input before Flink's batch keyed-state backend advances to another key.
     *
     * <p>The batch backend clears keyed state on every key switch because it assumes that an
     * operator fully processes one key before returning to its input loop. Action execution
     * normally spans mailbox continuations, so streaming backends deliberately keep multiple keys
     * in flight. Under the batch backend, drain those continuations here to honor its processing
     * contract without changing streaming concurrency.
     */
    private void waitForCurrentInputInBatchMode() throws Exception {
        if (usesBatchExecutionKeyedStateBackend) {
            waitInFlightEventsFinished();
        }
    }

    private void applyActionStateUpdates(ActionTask task) throws Exception {
        RunnerContextImpl context = task.getRunnerContext();
        context.persistMemory();
        applyTimerOperations(context.getTimerOperations(), task.getTraceContext());
    }

    private void applyTimerOperations(List<TimerOperation> operations, TraceContext ownerContext)
            throws Exception {
        for (TimerOperation operation : operations) {
            String id = operation.getTimerId();
            TimerOperation previous = stateManager.getTimerRegistrations().get(id);
            if (previous != null) {
                if (previous.getTimeDomain() == TimeDomain.EVENT_TIME) {
                    timerService.deleteEventTimeTimer(id, previous.getTime());
                } else {
                    timerService.deleteProcessingTimeTimer(id, previous.getTime());
                }
            }
            if (operation.getEventBytes() == null) {
                stateManager.getTimerRegistrations().remove(id);
            } else {
                checkState(
                        !operation.isRelative(), "Timer deadline must be resolved before commit");
                if (operation.getMode() == TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER) {
                    operation = operation.withOwnerContext(ownerContext);
                }
                stateManager.getTimerRegistrations().put(id, operation);
                registerNativeTimer(id, operation);
            }
        }
    }

    @Override
    public void onProcessingTime(InternalTimer<Object, String> timer) throws Exception {
        if (planUpdateHandler.isWaitingForCommit()) {
            planUpdateHandler.deferTimer(
                    () -> {
                        setCurrentKey(timer.getKey());
                        onProcessingTime(timer);
                    });
            return;
        }
        TimerOperation registration =
                stateManager.getTimerRegistrations().get(timer.getNamespace());
        // Wait until this key's Actions finish recovery and apply their timer operations.
        // Flink has already removed this fired timer; keep its registration in keyed state
        // so the remaining timers can be re-registered after recovery.
        if (recoveringTimerKeys.contains(timer.getKey())) {
            return;
        }
        Event event = registration.restoreEvent(eventSerializer);
        if (registration.getMode() == TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER) {
            Object key = timer.getKey();
            checkState(activeRuns.containsKey(key), "Timer owner run is not active");
            TraceContext owner = registration.restoreOwnerContext();
            boolean idle = !stateManager.hasMoreActionTasks();
            processEvent(
                    key,
                    owner.getBusinessKey(),
                    event,
                    actionOutputEventTraceContext(owner, event),
                    false,
                    true);
            stateManager.getTimerRegistrations().remove(timer.getNamespace());
            // Start mailbox scheduling only if processEvent added tasks to an empty queue;
            // the parallel engine already schedules them in processEvent.
            if (!parallelExecutionWithoutCoroutineEnabled
                    && idle
                    && stateManager.hasMoreActionTasks()) {
                mailboxExecutor.submit(
                        () ->
                                tryProcessActionTaskForKey(
                                        key, owner.getBusinessKey(), owner.getInputRunId()),
                        "process timer action task");
            }
            maybeFinishCurrentInput(key, owner.getInputRunId());
        } else {
            stateManager.getTimerRegistrations().remove(timer.getNamespace());
            admitRunEvent(event);
        }
    }

    @Override
    public void onEventTime(InternalTimer<Object, String> timer) throws Exception {
        TimerOperation registration =
                stateManager.getTimerRegistrations().get(timer.getNamespace());
        // As with processing time, apply recovered Action effects before delivering timer Events.
        if (recoveringTimerKeys.contains(timer.getKey())) {
            return;
        }
        Event event = registration.restoreEvent(eventSerializer);
        if (pendingTimerWatermark != null) {
            watermarkTimerEvents.add(event.getId().toString());
        }
        stateManager.getTimerRegistrations().remove(timer.getNamespace());
        admitRunEvent(event);
    }

    /** Resolves one context key for an input and reuses it for the entire agent run. */
    private void processInputEvent(Object key, Event inputEvent) throws Exception {
        final String contextKey;
        final TraceContext inputRunContext;
        try {
            contextKey = resolveContextKey(key);
            inputRunContext = TraceContext.forInputRun(contextKey, agentPlan.getAgentName());
        } catch (Exception e) {
            builtInMetrics.markInputEventFailed(inputEvent);
            throw e;
        }
        builtInMetrics.markInputRunStarted(inputEvent, inputRunContext);
        try {
            TraceContext eventTraceContext =
                    TraceContext.forEvent(
                            inputRunContext,
                            inputEvent.getType(),
                            inputEvent.getId().toString(),
                            null,
                            null);
            processEvent(key, contextKey, inputEvent, eventTraceContext, true);
        } catch (Exception e) {
            builtInMetrics.markInputRunFailed(inputRunContext.getInputRunId());
            throw e;
        }
    }

    /**
     * Assigns a root (input) event's replay-stable occurrence identity, derived from its business
     * key and sequence number. Assigned unconditionally, independent of whether durable execution
     * is enabled, so chat and internal-subagent call paths can rely on it too.
     */
    private void assignRootOccurrenceId(Object key, Event event) throws Exception {
        String businessKeyIdentity = occurrenceIdentityKeyEncoder.generateBusinessKeyIdentity(key);
        event.setOccurrenceId(
                RuntimeIdentity.deriveRootEventOccurrenceId(
                        businessKeyIdentity, stateManager.getSequenceNumber()));
    }

    /** Processes an Action's output Event with its producer and upstream references populated. */
    private void processActionOutputEvent(
            Object key, String contextKey, Event outputEvent, ActionTask actionTask)
            throws Exception {
        processEvent(
                key,
                contextKey,
                outputEvent,
                actionOutputEventTraceContext(actionTask.getTraceContext(), outputEvent));
    }

    private static TraceContext actionOutputEventTraceContext(
            TraceContext actionTraceContext, Event event) {
        return TraceContext.forEvent(
                actionTraceContext,
                event.getType(),
                event.getId().toString(),
                (String) actionTraceContext.getEntityMetadata().get("triggerEventId"),
                actionTraceContext.getEntityName());
    }

    /** Processes an Event whose identity and source references are already populated. */
    private void processEvent(
            Object key, String contextKey, Event event, TraceContext eventTraceContext)
            throws Exception {
        processEvent(key, contextKey, event, eventTraceContext, false);
    }

    private void processEvent(
            Object key,
            String contextKey,
            Event event,
            TraceContext eventTraceContext,
            boolean rootEvent)
            throws Exception {
        processEvent(key, contextKey, event, eventTraceContext, rootEvent, false);
    }

    private void processEvent(
            Object key,
            String contextKey,
            Event event,
            TraceContext eventTraceContext,
            boolean rootEvent,
            boolean continueCurrentRun)
            throws Exception {
        eventRouter.notifyEventProcessed(event, eventTraceContext);

        if (event instanceof SubgraphEvent) {
            SubgraphEvent envelope = (SubgraphEvent) event;
            SubgraphInvocation<?> call =
                    contextManager.getSubgraphCalls().get(envelope.getInvocationId());
            for (Action action : call.dispatch(envelope.getDelegate())) {
                stateManager.addActionTask(
                        createActionTask(
                                key,
                                action,
                                envelope,
                                stateManager.getSequenceNumber(),
                                eventTraceContext));
            }
            return;
        }

        boolean isInputEvent = !continueCurrentRun && (rootEvent || EventUtil.isInputEvent(event));
        if (EventUtil.isOutputEvent(event)) {
            // If the event is an OutputEvent, we send it downstream.
            OUT outputData =
                    eventRouter.getOutputFromOutputEvent(
                            event, pythonBridge.getPythonActionExecutor());
            if (event.hasSourceTimestamp()) {
                output.collect(
                        eventRouter
                                .getReusedStreamRecord()
                                .replace(outputData, event.getSourceTimestamp()));
            } else {
                eventRouter.getReusedStreamRecord().eraseTimestamp();
                output.collect(eventRouter.getReusedStreamRecord().replace(outputData));
            }
        } else {
            boolean freshRecordRound = false;
            if (isInputEvent) {
                // If the event is an InputEvent, we mark that the key is currently being processed.
                if (!stateManager.hasMoreActionTasks()) {
                    // No tasks in flight for this key: this input record starts a fresh record
                    // processing round.
                    freshRecordRound = true;
                }
                stateManager.addProcessingKey(key);
                activeRuns.put(key, new ActiveRun(nextRecordIndex++, event.getId().toString()));
                stateManager.initOrIncSequenceNumber();
                assignRootOccurrenceId(key, event);
                if (freshRecordRound) {
                    // Announced once the record's own bookkeeping is in place and before anything
                    // it triggers, so a listener never sees this record's action callbacks outside
                    // the bracket: emitting the begin event can already hand a task to a worker.
                    notifyRecordStart(key);
                }
                tryEmitAgentRunBeginEvent(key, contextKey, event, eventTraceContext);
            }
            // We then obtain the triggered action and add ActionTasks to the waiting processing
            // queue.
            List<Action> triggerActions = eventRouter.getActionsTriggeredBy(event);
            if (triggerActions != null && !triggerActions.isEmpty()) {
                for (Action triggerAction : triggerActions) {
                    enqueueActionTask(
                            createActionTask(
                                    key,
                                    triggerAction,
                                    event,
                                    stateManager.getSequenceNumber(),
                                    eventTraceContext));
                    if (parallelExecutionWithoutCoroutineEnabled) {
                        // Add one task node per queued task; a worker pulls+prepares it later.
                        executionCoordinator.addTask(key);
                    }
                }
            } else if (isInputEvent && parallelExecutionWithoutCoroutineEnabled) {
                stateManager.addActionTask(
                        createActionTask(
                                key,
                                INTERNAL_NOOP_INPUT_ACTION,
                                event,
                                stateManager.getSequenceNumber(),
                                eventTraceContext));
                executionCoordinator.addTask(key);
            }
        }

        if (isInputEvent && !parallelExecutionWithoutCoroutineEnabled) {
            // Kick mail for the normal engine only: it has no workers, so processActionTaskForKey
            // runs from the mail. The parallel engine's addTask above already dispatched permits.
            mailboxExecutor.submit(
                    () ->
                            tryProcessActionTaskForKey(
                                    key, contextKey, eventTraceContext.getInputRunId()),
                    "process action task");
        }
    }

    /**
     * Attempts to emit an {@link AgentRunBeginEvent} for the input before any action triggered by
     * that input executes.
     */
    private void tryEmitAgentRunBeginEvent(
            Object key, String contextKey, Event inputEvent, TraceContext inputEventTraceContext)
            throws Exception {
        if (!agentRunBeginEventEnabled) {
            return;
        }
        Map<String, Object> stm = new LinkedHashMap<>();
        Iterable<Map.Entry<String, MemoryObjectImpl.MemoryItem>> entries =
                stateManager.getShortTermMemState().entries();
        if (entries != null) {
            for (Map.Entry<String, MemoryObjectImpl.MemoryItem> entry : entries) {
                MemoryObjectImpl.MemoryItem item = entry.getValue();
                if (item != null
                        && item.isValue()
                        && !MemoryObjectImpl.ROOT_KEY.equals(entry.getKey())) {
                    try {
                        stm.put(entry.getKey(), MemoryEventBuilder.normalizeValue(item.getValue()));
                    } catch (Exception | LinkageError e) {
                        LOG.warn(
                                "Skipping non-JSON-compatible STM value in AgentRunBeginEvent ({})",
                                e.getClass().getSimpleName());
                    }
                }
            }
        }
        final AgentRunBeginEvent beginEvent;
        try {
            beginEvent = new AgentRunBeginEvent(contextKey, stm);
        } catch (RuntimeException | LinkageError e) {
            LOG.warn(
                    "Skipping AgentRunBeginEvent because its value snapshot is not JSON-compatible ({})",
                    e.getClass().getSimpleName());
            return;
        }
        if (inputEvent.hasSourceTimestamp()) {
            beginEvent.setSourceTimestamp(inputEvent.getSourceTimestamp());
        }
        beginEvent.setOccurrenceId(
                RuntimeIdentity.deriveEmittedEventOccurrenceId(
                        RuntimeIdentity.deriveActionExecutionId(
                                inputEvent, AGENT_RUN_BEGIN_ACTION_NAME),
                        0));
        TraceContext beginTraceContext =
                TraceContext.forEvent(
                        inputEventTraceContext,
                        beginEvent.getType(),
                        beginEvent.getId().toString(),
                        inputEvent.getId().toString(),
                        AGENT_RUN_BEGIN_ACTION_NAME);
        processEvent(key, contextKey, beginEvent, beginTraceContext);
    }

    /** Kick mail used only on the normal engine to drive queued-task processing for a key. */
    private void tryProcessActionTaskForKey(
            Object key, String contextKey, @Nullable String inputRunId) {
        try {
            processActionTaskForKey(key, contextKey, inputRunId);
        } catch (Throwable t) {
            // MailboxExecutor.submit() stores task failures in its Future. Catch Throwable and
            // rethrow via execute() so Errors fail the task instead of leaving the key in-flight.
            mailboxExecutor.execute(
                    () ->
                            ExceptionUtils.rethrow(
                                    new ActionTaskExecutionException(
                                            "Failed to execute action task", t)),
                    "throw exception in mailbox");
        }
    }

    private void maybeFinishCurrentInput(Object key, @Nullable String inputRunId) throws Exception {
        setCurrentKey(key);
        if (!activeRuns.containsKey(key)
                || stateManager.hasMoreActionTasks()
                || (parallelExecutionWithoutCoroutineEnabled
                        && executionCoordinator.hasOutstanding(key))) {
            return;
        }
        // This key's Actions have finished recovery. Re-register the remaining timers
        // before checking whether the run still needs to wait for them.
        if (recoveringTimerKeys.remove(key)) {
            reregisterCurrentKeyTimers();
        }
        if (stateManager.hasCurrentRunTimers()) {
            return;
        }

        stateManager.getSensoryMemState().clear();
        durableExecManager.updateLastCompletedSequenceNumber(stateManager.getSequenceNumber());
        notifyRecordFinished(key);
        int removedCount = stateManager.removeProcessingKey(key);
        inFlightInputRecords--;
        ActiveRun finishedRun = activeRuns.remove(key);
        watermarkTimerEvents.remove(finishedRun.eventId);
        checkState(
                removedCount == 1,
                "Current processing key count for key "
                        + key
                        + " should be 1, but got "
                        + removedCount);
        checkState(
                eventRouter.getKeySegmentQueue().removeKey(key),
                "Current key" + key + " is missing from the segmentedQueue.");
        builtInMetrics.markInputRunCompleted(inputRunId);
        Event pendingInputEvent = pollNextPendingInputEvent();
        if (pendingInputEvent != null) {
            processInputEvent(key, pendingInputEvent);
        }
        processPendingWatermarks();
    }

    private void processActionTaskForKey(Object key, String contextKey, @Nullable String inputRunId)
            throws Exception {
        String currentInputRunId = inputRunId;
        try {
            // 1. Get an action task for the key.
            setCurrentKey(key);

            ActionTask actionTask = pollNextActionTask();
            if (actionTask == null) {
                maybeFinishCurrentInput(key, currentInputRunId);
                return;
            }
            currentInputRunId = actionTask.getTraceContext().getInputRunId();
            processActionTask(key, contextKey, actionTask);
        } catch (Exception e) {
            builtInMetrics.markInputRunFailed(currentInputRunId);
            throw e;
        }
    }

    private void processActionTask(Object key, String contextKey, ActionTask actionTask)
            throws Exception {
        // 2. Invoke the action task.
        long sequenceNumber = stateManager.getSequenceNumber();
        // A resumed Action keeps its first-dispatch priority for queued async work.
        boolean firstDispatch =
                !contextManager.hasContexts(actionTask)
                        || !contextManager.hasContinuationContext(actionTask);
        contextManager.createAndSetRunnerContext(
                actionTask,
                contextKey,
                agentPlan,
                resourceCache,
                metricGroup,
                jobIdentifier,
                this::checkMailboxThread,
                stateManager.getSensoryMemState(),
                stateManager.getShortTermMemState(),
                pythonBridge.getPythonRunnerContext(),
                ltm,
                this::createExecutionReportingContext);
        ContinuationContext continuationContext = contextManager.getContinuationContext(actionTask);
        if (firstDispatch && continuationContext != null) {
            ActiveRun activeRun = activeRuns.get(key);
            if (activeRun != null) {
                continuationContext.setPriority(activeRun.recordIndex, activeRun.nextTaskIndex++);
            }
        }
        notifyActionPrepared(actionTask);

        boolean isFinished;
        List<Event> outputEvents;
        Optional<ActionTask> generatedActionTaskOpt = Optional.empty();
        ActionState actionState =
                durableExecManager.maybeGetActionState(
                        key, sequenceNumber, actionTask.action, actionTask.event);

        // Check if action is already completed
        if (actionState != null && actionState.isCompleted()) {
            // Action has completed, skip execution and replay memory/events
            // TODO: unlike the executed path below (and the parallel engine's Work.commit), this
            //  replay path never calls contextManager.removeBundle(actionTask); the bundle lingers
            //  until close. Bounded during recovery, but asymmetric.
            LOG.debug(
                    "Skipping already completed action: {} for key: {}",
                    actionTask.action.getName(),
                    key);
            isFinished = true;
            outputEvents =
                    actionTask.validateOutputEvents(
                            completedActionOutputEvents(actionTask, actionState));
            MemoryUpdateReplayer.replay(
                    actionTask.getRunnerContext().getShortTermMemory(),
                    actionState.getShortTermMemoryUpdates());
            MemoryUpdateReplayer.replay(
                    actionTask.getRunnerContext().getSensoryMemory(),
                    actionState.getSensoryMemoryUpdates());
            actionTask
                    .getRunnerContext()
                    .getTimerOperations()
                    .addAll(actionState.getTimerOperations());
            notifyActionReused(actionTask);
            contextManager.removeContexts(actionTask);
        } else {
            // Initialize ActionState if not exists, or use existing one for recovery
            if (actionState == null) {
                durableExecManager.maybeInitActionState(
                        key, sequenceNumber, actionTask.action, actionTask.event);
                actionState =
                        durableExecManager.maybeGetActionState(
                                key, sequenceNumber, actionTask.action, actionTask.event);
            }

            try {
                notifyActionStarted(actionTask);
                // Set up durable execution context for fine-grained recovery
                durableExecManager.setupDurableExecutionContext(
                        actionTask, actionState, sequenceNumber);

                ActionTask.ActionTaskResult actionTaskResult;
                try {
                    if (actionTask instanceof JavaActionTask) {
                        ((JavaActionTask) actionTask).setEventSerializer(eventSerializer);
                    }
                    actionTaskResult =
                            actionTask.invoke(
                                    getRuntimeContext().getUserCodeClassLoader(),
                                    this.pythonBridge.getPythonActionExecutor());
                } catch (Throwable actionFailure) {
                    if (actionTask.isSubgraphEvent()
                            && contextManager
                                    .getSubgraphCalls()
                                    .get(((SubgraphEvent) actionTask.event).getInvocationId())
                                    .capturesActionFailure(actionFailure)) {
                        // Journal the terminal failure before completing the call. Root replay
                        // must not reinterpret a completed failed child as a successful empty
                        // graph.
                        SubgraphEvent envelope = (SubgraphEvent) actionTask.event;
                        LOG.warn(
                                "Action {} failed in subgraph {}",
                                actionTask.action.getName(),
                                envelope.getInvocationId(),
                                actionFailure);
                        actionTaskResult =
                                actionTask
                                .new ActionTaskResult(
                                        true,
                                        List.of(
                                                new SubgraphEvent(
                                                        envelope.getInvocationId(),
                                                        new SubgraphFailureEvent(actionFailure),
                                                        false)),
                                        null);
                    } else {
                        try {
                            actionTask.getRunnerContext().discardMemoryObservation();
                        } catch (Throwable discardFailure) {
                            if (discardFailure != actionFailure) {
                                actionFailure.addSuppressed(discardFailure);
                            }
                        }
                        ExceptionUtils.rethrowException(actionFailure);
                        throw new AssertionError("Unreachable after rethrowing action failure");
                    }
                }

                // We remove the contexts record from the map after the task is processed. It
                // will be recreated by transferContexts below if the action task has a generated
                // action task, meaning it is not finished.
                contextManager.removeContexts(actionTask);
                durableExecManager.removeDurableContext(actionTask);
                if (actionTaskResult.isFinished()) {
                    // Notify before persisting the result, so listeners observe the task
                    // before its completion becomes durable.
                    notifyActionFinishing(actionTask);
                    actionTask
                            .getRunnerContext()
                            .resolveTimerOperations(
                                    timerService.currentProcessingTime(),
                                    actionTask.getTraceContext(),
                                    actionTask.event.getSourceTimestamp(),
                                    RuntimeIdentity.deriveActionExecutionId(
                                            actionTask.event, actionTask.action.getName()));
                }
                for (Event emitted : actionTaskResult.getOutputEvents()) {
                    if (emitted.getOccurrenceId() == null) {
                        actionTask.getRunnerContext().assignOutputIdentity(emitted);
                    }
                }
                durableExecManager.maybePersistTaskResult(
                        key,
                        sequenceNumber,
                        actionTask.action,
                        actionTask.event,
                        actionTask.getRunnerContext(),
                        actionTaskResult);
                isFinished = actionTaskResult.isFinished();
                outputEvents = actionTaskResult.getOutputEvents();
                generatedActionTaskOpt = actionTaskResult.getGeneratedActionTask();
                if (isFinished) {
                    notifyActionFinished(actionTask);
                }
            } catch (Throwable t) {
                notifyActionFailed(actionTask, t);
                ExceptionUtils.rethrowException(t);
                // Unreachable; required for Java definite-assignment analysis.
                return;
            }
        }

        for (Event actionOutputEvent : outputEvents) {
            processActionOutputEvent(key, contextKey, actionOutputEvent, actionTask);
        }
        if (isFinished && actionTask.isSubgraphEvent()) {
            contextManager
                    .getSubgraphCalls()
                    .get(((SubgraphEvent) actionTask.event).getInvocationId())
                    .completeAction();
        }

        boolean currentInputEventFinished = false;
        if (isFinished) {
            actionTask
                    .getRunnerContext()
                    .getBuiltInMetrics()
                    .markActionExecuted(actionTask.action.getName());
            // Apply all effects before deciding whether this run can finish.
            applyActionStateUpdates(actionTask);
            currentInputEventFinished = !stateManager.hasMoreActionTasks();
        } else {
            checkState(
                    generatedActionTaskOpt.isPresent(),
                    "ActionTask not finished, but the generated action task is null.");

            // If the action task is not finished, we should get a new action task to continue the
            // execution.
            ActionTask generatedActionTask = generatedActionTaskOpt.get();

            // If the action task is not finished, we keep the contexts in memory for the
            // next generated ActionTask to be invoked.
            contextManager.transferContexts(actionTask, generatedActionTask, durableExecManager);
            notifyActionTransferred(actionTask, generatedActionTask);

            enqueueActionTask(generatedActionTask);
        }

        // 3. Process the next InputEvent or next action task
        if (currentInputEventFinished) {
            maybeFinishCurrentInput(key, actionTask.getTraceContext().getInputRunId());
        } else if (stateManager.hasMoreActionTasks()) {
            // If the current key has additional action tasks remaining, we should submit a new mail
            // to continue processing them.
            mailboxExecutor.submit(
                    () ->
                            tryProcessActionTaskForKey(
                                    key, contextKey, actionTask.getTraceContext().getInputRunId()),
                    "process action task");
        }
    }

    private List<Event> completedActionOutputEvents(
            ActionTask actionTask, ActionState actionState) {
        String invocationId =
                actionTask.isSubgraphEvent()
                        ? ((SubgraphEvent) actionTask.event).getInvocationId()
                        : null;
        List<Event> replayEvents = new ArrayList<>();
        for (Event event : actionState.getOutputEvents()) {
            if (!(event instanceof SubgraphEvent)) {
                replayEvents.add(event);
                continue;
            }
            SubgraphEvent emittedEnvelope = (SubgraphEvent) event;
            // Continue this graph using persisted outputs (including failures). Never restart a
            // nested call whose result this completed action already consumed.
            if (!emittedEnvelope.isBootstrap()
                    && emittedEnvelope.getInvocationId().equals(invocationId)) {
                replayEvents.add(event);
            }
        }
        return replayEvents;
    }

    @Override
    public void endInput() throws Exception {
        waitInFlightEventsFinished();
    }

    @VisibleForTesting
    public void waitInFlightEventsFinished() throws Exception {
        checkMailboxThread();
        while (true) {
            boolean hasProcessingKeys;
            if (parallelExecutionLock != null) {
                // Worker-pool engine: read under the lock so concurrent worker commits settle.
                parallelExecutionLock.acquireByMain();
                try {
                    hasProcessingKeys = stateManager.hasProcessingKeys();
                } finally {
                    parallelExecutionLock.release();
                }
            } else {
                hasProcessingKeys = stateManager.hasProcessingKeys();
            }
            if (!hasProcessingKeys) {
                return;
            }
            mailboxExecutor.yield();
        }
    }

    @Override
    public void close() throws Exception {
        // Close every component even when an earlier one fails, so a failing close cannot leak
        // the components behind it or skip super.close(). The first failure is rethrown with
        // the later ones suppressed. Signal both worker pools before joining either: Action-worker
        // interpreter cleanup can wait for a timed-out batch callback to release its lifecycle
        // lock.
        // Drain workers before resources; cached Python references must close before pythonBridge.
        //
        // The ladder catches Throwable, not Exception, and IOUtils.closeAll is deliberately not
        // used: both stop at the first non-Exception Throwable without closing what follows,
        // which is the very leak this method has to avoid.
        Throwable firstFailure = null;
        for (AutoCloseable closeable :
                new AutoCloseable[] {
                    executionCoordinator == null ? null : executionCoordinator::shutdown,
                    contextManager == null ? null : contextManager::shutdownAsyncExecutor,
                    executionCoordinator,
                    contextManager,
                    resourceCache,
                    pythonBridge,
                    traceLogWriter,
                    durableExecManager
                }) {
            if (closeable == null) {
                continue;
            }
            try {
                closeable.close();
            } catch (Throwable t) {
                firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
            }
        }

        try {
            super.close();
        } catch (Throwable t) {
            firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
        }

        if (firstFailure != null) {
            ExceptionUtils.rethrowException(firstFailure);
        }
    }

    @Override
    public void initializeState(StateInitializationContext context) throws Exception {
        super.initializeState(context);
        planUpdateHandler.initializeState(context, agentPlan);

        int maxParallelism = getRuntimeContext().getTaskInfo().getMaxNumberOfParallelSubtasks();
        occurrenceIdentityKeyEncoder =
                new ActionStateKeyEncoder(maxParallelism, getInputKeySerializer());
        durableExecManager.maybeInitActionStateStore(
                agentPlan.getConfig(), maxParallelism, getInputKeySerializer());

        stateManager = new OperatorStateManager();

        // Drop action-state records owned by other subtasks during rebuild. UnionListState
        // broadcasts every subtask's recovery marker, so a naive replay would load all keys into
        // every subtask's cache, where the foreign ones are never pruned (orphan-state leak).
        //
        // The ownership filter operates on the key-group embedded in the action-state record key.
        // The key-group was computed from the original typed key via
        // KeyGroupRangeAssignment.assignToKeyGroup, which matches how Flink assigns keyed-state
        // ownership. This avoids the type-dependent hashing mismatch that would occur if ownership
        // were reconstructed from the string form of the business key (e.g., Long(1) hashes to
        // key-group 86 while String("1") hashes to 54).
        KeyGroupRange currentSubtaskKeyGroupRange =
                stateManager.getCurrentSubtaskKeyGroupRange(maxParallelism, getRuntimeContext());
        IntPredicate ownershipFilter = currentSubtaskKeyGroupRange::contains;

        durableExecManager.handleRecovery(getOperatorStateBackend(), ownershipFilter);

        // Resolve the agent's stable job identifier:
        //  - If the user set it via AgentConfigOptions.JOB_IDENTIFIER, use that.
        //  - Otherwise fall back to the current Flink JobID, cached in operator
        //    state so the value remains stable across job restarts (Flink
        //    generates a fresh JobID on each restart).
        jobIdentifier = agentPlan.getConfig().get(JOB_IDENTIFIER);
        if (jobIdentifier == null) {
            String initialJobIdentifier = getRuntimeContext().getJobInfo().getJobId().toString();
            jobIdentifier =
                    StateUtils.getSingleValueFromState(
                            context, "identifier_state", String.class, initialJobIdentifier);
        }
    }

    private TypeSerializer<?> getInputKeySerializer() {
        return getKeyedStateBackend().getKeySerializer();
    }

    @Override
    public void prepareSnapshotPreBarrier(long checkpointId) throws Exception {
        super.prepareSnapshotPreBarrier(checkpointId);
        planUpdateHandler.prepareSnapshotPreBarrier(checkpointId, this::waitInFlightEventsFinished);
    }

    @Override
    public OperatorSnapshotFutures snapshotState(
            long checkpointId,
            long timestamp,
            CheckpointOptions checkpointOptions,
            CheckpointStreamFactory storageLocation)
            throws Exception {
        if (!parallelExecutionWithoutCoroutineEnabled) {
            return super.snapshotState(checkpointId, timestamp, checkpointOptions, storageLocation);
        }
        // Protect the entire synchronous backend capture, not just snapshotState(context).
        // Workers could otherwise mutate keyed state between that callback and the backend's
        // snapshot. Async calls release this lock and remain represented by in-flight state.
        parallelExecutionLock.acquireByMain();
        try {
            return super.snapshotState(checkpointId, timestamp, checkpointOptions, storageLocation);
        } finally {
            parallelExecutionLock.release();
        }
    }

    @Override
    public void snapshotState(StateSnapshotContext context) throws Exception {
        if (parallelExecutionWithoutCoroutineEnabled
                && !parallelExecutionLock.isHeldByCurrentThread()) {
            runWithParallelExecutionLock(() -> snapshotStateInternal(context));
        } else {
            snapshotStateInternal(context);
        }
    }

    private void snapshotStateInternal(StateSnapshotContext context) throws Exception {
        planUpdateHandler.snapshotState(context.getCheckpointId());
        durableExecManager.snapshotState(getKeyedStateBackend(), context.getCheckpointId());

        super.snapshotState(context);
    }

    @Override
    public void notifyCheckpointComplete(long checkpointId) throws Exception {
        if (parallelExecutionWithoutCoroutineEnabled) {
            runWithParallelExecutionLock(() -> notifyCheckpointCompleteInternal(checkpointId));
        } else {
            notifyCheckpointCompleteInternal(checkpointId);
        }
    }

    private void notifyCheckpointCompleteInternal(long checkpointId) throws Exception {
        durableExecManager.notifyCheckpointComplete(checkpointId);
        super.notifyCheckpointComplete(checkpointId);
    }

    @Override
    public void notifyCheckpointAborted(long checkpointId) throws Exception {
        if (parallelExecutionWithoutCoroutineEnabled) {
            runWithParallelExecutionLock(() -> notifyCheckpointAbortedInternal(checkpointId));
        } else {
            notifyCheckpointAbortedInternal(checkpointId);
        }
    }

    private void notifyCheckpointAbortedInternal(long checkpointId) throws Exception {
        durableExecManager.notifyCheckpointAborted(checkpointId);
        super.notifyCheckpointAborted(checkpointId);
    }

    private MailboxProcessor getMailboxProcessor() throws Exception {
        Field field = MailboxExecutorImpl.class.getDeclaredField("mailboxProcessor");
        field.setAccessible(true);
        return (MailboxProcessor) field.get(mailboxExecutor);
    }

    private void checkMailboxThread() {
        checkState(
                mailboxProcessor.isMailboxThread(),
                "Expected to be running on the task mailbox thread, but was not.");
    }

    private void notifyActionStarted(ActionTask actionTask) {
        if (actionTask.isExecutionStartedNotified()) {
            return;
        }
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            listener.onActionStarted(actionTask);
        }
        actionTask.markExecutionStartedNotified();
    }

    private void registerBuiltInLifecycleListeners() {
        addTaskLifecycleListener(
                new TraceTaskLifecycleListener(
                        record ->
                                observeExecutionRecord(
                                        record.getContext().getEntityName(), record)));
    }

    /**
     * Creates call reporting context for one Action execution. Complete observations reach the
     * built-in writer and metrics first, followed by registered listeners.
     */
    private ExecutionReportingContext createExecutionReportingContext(ActionTask actionTask) {
        // Bind to this execution's resources: the shared RunnerContext may have switched to
        // another Agent by the time an asynchronous call reports its outcome.
        RunnerContextImpl.ResourceScope scope = contextManager.getResourceScope(actionTask);
        ResourceCache executionResources =
                scope == null ? resourceCache : scope.getChildResourceCache();
        ComponentExecutionListener metricListener =
                builtInMetrics.createComponentMetricListener(
                        actionTask.getAction().getName(),
                        name -> executionResources.hasResource(name, ResourceType.TOOL));
        List<ComponentExecutionListener> listeners = new ArrayList<>();
        listeners.add(
                record -> {
                    traceLogWriter.appendAndFlush(record);
                    metricListener.onExecutionReported(record);
                });
        listeners.addAll(componentExecutionListeners);
        return new ExecutionReportingContext(actionTask.getTraceContext(), listeners);
    }

    private void observeExecutionRecord(String actionName, TraceRecord record) {
        traceLogWriter.appendAndFlush(record);
        builtInMetrics.markExecutionRecord(actionName, record);
    }

    /**
     * Materializes every sub-agent setup, in either language, and registers the ones that observe
     * the task lifecycle. A Java setup joins this operator's listeners directly; a Python setup
     * lives in the Python runtime, so it joins the Python runtime's listeners and this operator
     * notifies them through a single bridge listener.
     *
     * <p>The bridge listener is registered when the Python runtime has any sub-agent setup to
     * notify: an external Python setup materialized eagerly here, or an internal sub-agent whose
     * Java-owned child plan leaves its caller-facing handle to be built lazily in the Python
     * runtime. Any Python action can call an internal sub-agent, regardless of the language in
     * which its descriptor was declared.
     *
     * <p>Runs while the operator opens, after the Python bridge is up, because the Python runtime
     * materializes the setups it owns.
     */
    private void registerSubagentSetups() throws Exception {
        boolean pythonSetupRegistered = false;
        boolean internalSetupRegistered = false;
        for (Resource setup : resourceCache.eagerMaterialize(ResourceType.AGENT)) {
            if (setup instanceof PythonRuntimeResource) {
                pythonSetupRegistered |=
                        pythonBridge
                                .getPythonActionExecutor()
                                .addTaskLifecycleListener(
                                        ((PythonRuntimeResource) setup).getPythonResource());
            } else if (setup instanceof SubagentSetup) {
                addTaskLifecycleListener(resourceCache.getSubagentExecutor((SubagentSetup) setup));
            } else if (setup instanceof TaskLifecycleListener) {
                addTaskLifecycleListener((TaskLifecycleListener) setup);
            }
            if (setup instanceof InternalSubagentSetup) {
                internalSetupRegistered = true;
                InternalSubagentSetup internalSetup = (InternalSubagentSetup) setup;
                bootstrapAgentResources(
                        internalSetup.getOrCreateChildCache(
                                getRuntimeContext().getUserCodeClassLoader(), resourceCache));
            }
        }
        if (pythonSetupRegistered || (pythonBridge.isInitialized() && internalSetupRegistered)) {
            addTaskLifecycleListener(
                    new PythonTaskLifecycleListener(pythonBridge.getPythonActionExecutor()));
        }
    }

    /**
     * Materializes the AGENT resources of a nested child cache and recurses into the child plans of
     * internal setups — the plan tree is a DAG because cycles are rejected at compile time, so this
     * terminates — so every nested setup exists, with its lifecycle listeners registered, before
     * the first record.
     */
    private void bootstrapAgentResources(ResourceCache cache) throws Exception {
        for (Resource resource : cache.eagerMaterialize(ResourceType.AGENT)) {
            if (resource instanceof SubagentSetup) {
                addTaskLifecycleListener(cache.getSubagentExecutor((SubagentSetup) resource));
            } else if (resource instanceof TaskLifecycleListener) {
                taskLifecycleListeners.add((TaskLifecycleListener) resource);
            }
            if (resource instanceof InternalSubagentSetup) {
                InternalSubagentSetup setup = (InternalSubagentSetup) resource;
                bootstrapAgentResources(
                        setup.getOrCreateChildCache(
                                getRuntimeContext().getUserCodeClassLoader(), resourceCache));
            }
        }
    }

    /**
     * Registers a listener for input processing and Action progress. The registration itself is not
     * part of the operator state, so it must happen before records are processed.
     */
    public void addTaskLifecycleListener(TaskLifecycleListener listener) {
        taskLifecycleListeners.add(listener);
    }

    /**
     * Registers a listener for calls made within each Action. The registration itself is not part
     * of the operator state, so it must happen before records are processed.
     */
    public void addComponentExecutionListener(ComponentExecutionListener listener) {
        componentExecutionListeners.add(listener);
    }

    private void notifyRecordStart(Object key) {
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            listener.onRecordStart(key);
        }
    }

    private void notifyActionPrepared(ActionTask task) {
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            listener.onActionPrepared(task);
        }
    }

    private void notifyActionTransferred(ActionTask from, ActionTask to) {
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            listener.onActionTransferred(from, to);
        }
    }

    private void notifyActionFinishing(ActionTask task) {
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            listener.onActionFinishing(task);
        }
    }

    private void notifyActionFinished(ActionTask task) {
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            listener.onActionFinished(task);
        }
    }

    private void notifyActionReused(ActionTask task) {
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            listener.onActionReused(task);
        }
    }

    private void notifyActionFailed(ActionTask task, Throwable error) {
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            try {
                listener.onActionFailed(task, error);
            } catch (Throwable listenerError) {
                if (listenerError != error) {
                    error.addSuppressed(listenerError);
                }
            }
        }
    }

    private void notifyRecordFinished(Object key) throws Exception {
        contextManager.getSubgraphCalls().finishRecord(key);
        for (TaskLifecycleListener listener : taskLifecycleListeners) {
            listener.onRecordFinished(key);
        }
    }

    /** Re-registers the current key's remaining timers using their original deadlines. */
    private void reregisterCurrentKeyTimers() throws Exception {
        for (Map.Entry<String, TimerOperation> entry :
                stateManager.getTimerRegistrations().entries()) {
            registerNativeTimer(entry.getKey(), entry.getValue());
        }
    }

    private void registerNativeTimer(String id, TimerOperation operation) {
        if (operation.getTimeDomain() == TimeDomain.EVENT_TIME) {
            timerService.registerEventTimeTimer(id, operation.getTime());
            if (operation.getTime() <= timerService.currentWatermark()) {
                scheduleEventTimerCheck();
            }
        } else {
            timerService.registerProcessingTimeTimer(id, operation.getTime());
        }
    }

    private ActionTask createActionTask(
            Object key,
            Action action,
            Event event,
            long sequenceNumber,
            TraceContext eventTraceContext) {
        TraceContext actionTraceContext =
                TraceContext.forAction(
                        eventTraceContext, action.getName(), event.getId().toString());
        if (action.getExec() instanceof JavaFunction) {
            return new JavaActionTask(key, event, action, sequenceNumber, actionTraceContext);
        } else if (action.getExec() instanceof PythonFunction) {
            return new PythonActionTask(key, event, action, sequenceNumber, actionTraceContext);
        } else {
            throw new IllegalStateException(
                    "Unsupported action type: " + action.getExec().getClass());
        }
    }

    /** Returns one textual context key for Java and PyFlink keyed streams. */
    private String resolveContextKey(Object key) {
        PythonActionExecutor pythonActionExecutor =
                pythonBridge == null ? null : pythonBridge.getPythonActionExecutor();
        return resolveContextKey(key, inputIsJava, pythonKeyIsPickled, pythonActionExecutor);
    }

    @VisibleForTesting
    static String resolveContextKey(
            Object key,
            boolean inputIsJava,
            boolean pythonKeyIsPickled,
            @Nullable PythonActionExecutor pythonActionExecutor) {
        if (inputIsJava) {
            return String.valueOf(key);
        }
        checkState(
                pythonActionExecutor != null,
                "PythonActionExecutor must be initialized for a PyFlink keyed stream");
        return pythonActionExecutor.resolveKeyText(key, pythonKeyIsPickled);
    }

    private void enqueuePendingInputEvent(Event event) throws Exception {
        stateManager.addPendingInputEvent(event);
        builtInMetrics.markPendingInputEventEnqueued();
    }

    @Nullable
    private Event pollNextPendingInputEvent() throws Exception {
        Event event = stateManager.pollNextPendingInputEvent();
        if (event != null) {
            builtInMetrics.markPendingInputEventDequeued();
        }
        return event;
    }

    private void enqueueActionTask(ActionTask actionTask) throws Exception {
        stateManager.addActionTask(actionTask);
        builtInMetrics.markActionTaskEnqueued(
                actionTask.getTraceContext(), actionTask.isExecutionStartedNotified());
    }

    @Nullable
    private ActionTask pollNextActionTask() throws Exception {
        ActionTask actionTask = stateManager.pollNextActionTask();
        if (actionTask != null && !isInternalNoopInputAction(actionTask.action)) {
            builtInMetrics.markActionTaskDequeued(
                    actionTask.getTraceContext(), actionTask.isExecutionStartedNotified());
        }
        return actionTask;
    }

    private void tryResumeProcessActionTasks() throws Exception {
        // Merge before enumerating pending tasks, including keys with only in-flight work.
        // Run for both engines so a checkpoint can also be restored after upgrading to JDK 21.
        stateManager.restoreInFlightActionTasks(getKeyedStateBackend());
        stateManager.forEachActionTaskKey(
                getKeyedStateBackend(),
                (key, state) -> {
                    List<ActionTask> rootTasks = new ArrayList<>();
                    for (ActionTask task : state.get()) {
                        if (!task.isSubgraphEvent()) {
                            rootTasks.add(task);
                        }
                    }

                    // Retain only root tasks: replaying them regenerates the call tree, while
                    // completedActionOutputEvents restores graph events from completed child state.
                    // Retaining child tasks would run them alongside the regenerated copies.
                    // Dropping children cannot strand a key: a child task is persisted only while
                    // its root caller still awaits it (the caller resumes only after the child
                    // quiesces), so the root is always retained here to drive the replay.
                    state.update(rootTasks);
                    for (ActionTask actionTask : rootTasks) {
                        builtInMetrics.restoreActionTask(
                                actionTask.getTraceContext(),
                                actionTask.isExecutionStartedNotified());
                    }
                });

        Iterable<Object> keys = stateManager.getProcessingKeys();
        long activeInputRuns = 0L;
        if (keys != null) {
            int maxParallelism = getRuntimeContext().getTaskInfo().getMaxNumberOfParallelSubtasks();
            KeyGroupRange currentSubtaskKeyGroupRange =
                    stateManager.getCurrentSubtaskKeyGroupRange(
                            maxParallelism, getRuntimeContext());
            Set<Object> ownedKeys = new LinkedHashSet<>();
            for (Object key : keys) {
                if (!stateManager.isKeyOwnedByCurrentSubtask(
                        key, maxParallelism, currentSubtaskKeyGroupRange)) {
                    continue;
                }
                if (!ownedKeys.add(key)) {
                    continue;
                }
                recoveringTimerKeys.add(key);
                eventRouter.getKeySegmentQueue().addKeyToLastSegment(key);
                activeRuns.put(key, new ActiveRun(nextRecordIndex++, null));
                // Align with the task-level replay: re-emit the record start for the resumed round
                // so listeners observe a paired start/finished bracket as well. Emitted before
                // either engine dispatches, so no callback for this record can precede it.
                notifyRecordStart(key);
                if (parallelExecutionWithoutCoroutineEnabled) {
                    // Restored tasks were never enqueued through processEvent: add one node per
                    // queued task; the worker-completion path finishes the input (no kick mail).
                    setCurrentKey(key);
                    int queued = stateManager.countActionTasks();
                    for (int i = 0; i < queued; i++) {
                        executionCoordinator.addTask(key);
                    }
                    if (queued == 0) {
                        // A checkpoint can capture a run waiting only for timers.
                        // Guard its keyed-state access against other keys' worker Actions.
                        mailboxExecutor.execute(
                                () ->
                                        runWithParallelExecutionLock(
                                                () ->
                                                        tryProcessActionTaskForKey(
                                                                key, resolveContextKey(key), null)),
                                "resume waiting run");
                    }
                } else {
                    // The normal engine has no workers; the kick mail drives
                    // processActionTaskForKey.
                    String contextKey = resolveContextKey(key);
                    mailboxExecutor.submit(
                            () -> tryProcessActionTaskForKey(key, contextKey, null),
                            "process action task");
                }
            }
            stateManager.replaceProcessingKeys(new ArrayList<>(ownedKeys));
            // Each recovered key has one active input record occupying in-flight budget; queued
            // pending records for these keys are added below.
            inFlightInputRecords = ownedKeys.size();
            activeInputRuns = ownedKeys.size();
        }
        builtInMetrics.restoreActiveInputRuns(activeInputRuns);

        long[] pendingInputEvents = {0L};
        // Recovered pending input records will each be dequeued, processed, and decremented when
        // they finish, so they must occupy in-flight budget too — count one unit per pending event.
        stateManager.forEachPendingInputEventKey(
                getKeyedStateBackend(),
                (key, state) ->
                        state.get()
                                .forEach(
                                        event -> {
                                            inFlightInputRecords++;
                                            pendingInputEvents[0]++;
                                            eventRouter
                                                    .getKeySegmentQueue()
                                                    .addKeyToLastSegment(key);
                                        }));
        builtInMetrics.restorePendingInputEvents(pendingInputEvents[0]);
        // Re-arm registrations whose native callback was consumed while waiting for restored
        // Actions. Flink deduplicates registrations whose native timer already survived.
        stateManager.forEachTimerKey(
                getKeyedStateBackend(),
                (key, state) -> {
                    setCurrentKey(key);
                    for (TimerOperation registration : state.values()) {
                        if (registration.getMode() == TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER) {
                            builtInMetrics.restoreInputRun(registration.restoreOwnerContext());
                        }
                    }
                    reregisterCurrentKeyTimers();
                });
    }

    private void runWithParallelExecutionLock(ThrowingRunnable<? extends Exception> action)
            throws Exception {
        boolean acquired = false;
        try {
            parallelExecutionLock.acquireByMain();
            acquired = true;
            action.run();
        } finally {
            if (acquired) {
                parallelExecutionLock.release();
            }
        }
    }

    /**
     * Closes the task's execution phase before its worker releases the lock, so the phase's
     * lifecycle pairing survives a handoff to another worker or to the mailbox. The task keeps its
     * contexts; only its claim on the shared runner context is given up.
     */
    void suspendParallelAction(ActionTask task) {
        parallelExecutionLock.checkReentrant();
        checkState(contextManager.isLifecycleActive(task), "Action is not active.");
        contextManager.setLifecycleActive(task, false);
        notifyActionTransferred(task, task);
    }

    /**
     * Reopens the task's execution phase after ownership is re-acquired: rebinds the shared context
     * to the task, then re-emits preparation for the phase about to run.
     */
    void resumeParallelAction(Object key, ActionTask task) {
        parallelExecutionLock.checkReentrant();
        checkState(!contextManager.isLifecycleActive(task), "Action is already active.");
        contextManager.restore(key, task);
        prepareParallelAction(task);
    }

    private void prepareParallelAction(ActionTask task) {
        // The synthetic noop input action stays lifecycle-silent.
        if (!isInternalNoopInputAction(task.action)) {
            // Framework state first, then the announcement: onActionPrepared says this task's
            // execution phase is open, so the flag suspend/resume check must already say so.
            contextManager.setLifecycleActive(task, true);
            notifyActionPrepared(task);
        }
    }

    /**
     * Installs the parallel engine's subgraph bootstrap dispatcher on a freshly bound task context.
     *
     * <p>Under continuations a caller that issues a graph call yields next and the operator
     * dispatches the bootstrap when it drains that yield. This engine runs an action to completion
     * in one turn, so there is no yield to drain and the graph has to start at issue time or the
     * caller waits for one the operator was never told to start. Only bootstrap events go early;
     * ordinary graph events stay buffered until the action completes.
     */
    void installParallelSubgraphBootstrap(ActionTask task) {
        if (!parallelExecutionWithoutCoroutineEnabled) {
            return;
        }
        RunnerContextImpl context = task.getRunnerContext();
        ContinuationContext continuation = contextManager.getContinuationContext(task);
        context.setSubgraphBootstrapDispatcher(
                () -> {
                    parallelExecutionLock.checkReentrant();
                    for (Event event :
                            task.validateOutputEvents(
                                    context.drainEventsAtActionYield(
                                            task.getEvent().getSourceTimestamp()))) {
                        dispatchParallelSubgraphEvent(
                                task,
                                (SubgraphEvent) event,
                                continuation.getRecordIndex(),
                                continuation.getTaskIndex());
                    }
                });
    }

    /**
     * Routes one call event on the parallel engine: registers every action the invocation matches,
     * then submits each as a dependent action. Dependents commit independently of the root FIFO, so
     * a caller blocked waiting for its graph cannot hold up the very commits that complete it.
     */
    private void dispatchParallelSubgraphEvent(
            ActionTask caller, SubgraphEvent envelope, long recordIndex, long taskIndex)
            throws Exception {
        SubgraphInvocation<?> call =
                contextManager.getSubgraphCalls().get(envelope.getInvocationId());
        TraceContext eventTraceContext =
                actionOutputEventTraceContext(caller.getTraceContext(), envelope);
        eventRouter.notifyEventProcessed(envelope, eventTraceContext);
        List<Action> actions = call.dispatch(envelope.getDelegate());
        for (Action action : actions) {
            checkState(
                    action.getExec() instanceof JavaFunction,
                    "Parallel graph calls require Java actions, but %s is not.",
                    action.getName());
        }
        for (Action action : actions) {
            ActionTask child =
                    createActionTask(
                            caller.getKey(),
                            action,
                            envelope,
                            caller.getSequenceNumber(),
                            eventTraceContext);
            executionCoordinator.addDependentTask(
                    new Work(child), caller.getKey(), recordIndex, taskIndex);
        }
    }

    /**
     * A single action task's full worker lifecycle on the parallel engine: a pool thread {@code
     * setup}s and {@code execute}s it under the lock; the mailbox thread later restores and commits
     * it. All task-specific processing lives here; the operator keeps only mailbox flow.
     */
    private final class Work implements ParallelExecutionTask {
        /** A dependent action's task, or {@code null} for a root work that pulls its own. */
        @Nullable private final ActionTask submittedTask;

        private Object key;
        private long recordIndex;
        private long taskIndex;
        private String contextKey;

        private ActionTask actionTask;
        private long sequenceNumber;
        private boolean replayCompletedAction;

        /**
         * Whether this work's action reports lifecycle callbacks (the noop input action does not).
         */
        private boolean lifecyclePrepared;

        @Nullable private ActionTask.ActionTaskResult result;
        @Nullable private Throwable failure;

        private Work() {
            this(null);
        }

        private Work(@Nullable ActionTask submittedTask) {
            this.submittedTask = submittedTask;
        }

        @Override
        public void setup(Object key, long recordIndex, long taskIndex) {
            this.key = key;
            this.recordIndex = recordIndex;
            this.taskIndex = taskIndex;
            this.contextKey = resolveContextKey(key);
        }

        @Override
        public void execute() {
            try {
                // Pull + prepare under the lock hold: pairing the FIFO poll with the under-lock
                // taskIndex keeps the (taskIndex, task) binding correct across concurrent workers.
                // createAndSetRunnerContext already binds the context on this thread.
                setCurrentKey(key);
                ActionTask task = submittedTask == null ? pollNextActionTask() : submittedTask;
                checkState(task != null, "Action task queue was empty.");
                this.actionTask = task;

                // Child graphs are regenerated by their root's replay, just as on the
                // continuation engine. Only root FIFO indices are unique within this key.
                if (submittedTask == null) {
                    stateManager.addInFlightActionTask(taskIndex, task);
                }

                contextManager.createAndSetRunnerContext(
                        task,
                        contextKey,
                        agentPlan,
                        resourceCache,
                        metricGroup,
                        jobIdentifier,
                        parallelExecutionLock::checkReentrant,
                        stateManager.getSensoryMemState(),
                        stateManager.getShortTermMemState(),
                        pythonBridge.getPythonRunnerContext(),
                        ltm,
                        ActionExecutionOperator.this::createExecutionReportingContext);

                lifecyclePrepared = !isInternalNoopInputAction(task.action);
                prepareParallelAction(task);

                long seq = stateManager.getSequenceNumber();
                ActionState state =
                        durableExecManager.maybeGetActionState(key, seq, task.action, task.event);
                boolean replay = state != null && state.isCompleted();
                if (!replay) {
                    if (state == null) {
                        durableExecManager.maybeInitActionState(key, seq, task.action, task.event);
                        state =
                                durableExecManager.maybeGetActionState(
                                        key, seq, task.action, task.event);
                    }
                    durableExecManager.setupDurableExecutionContext(task, state, seq);
                }

                // Recording the key and action task on the continuation context uses its
                // JDK<21-only
                // internals, so it lives on the operator's JDK<21 parallel MVP path and is never
                // reached on JDK 21.
                ContinuationContext context =
                        checkNotNull(
                                contextManager.getContinuationContext(task),
                                "Missing continuation context for action task");
                context.setKey(key);
                context.setActionTask(task);
                context.setPriority(recordIndex, taskIndex);
                // Bound after the priority, so a call this action issues dispatches its graph at
                // this work's priority.
                installParallelSubgraphBootstrap(task);

                this.sequenceNumber = seq;
                this.replayCompletedAction = replay;

                // Run: replay a durably-completed action from its persisted state, or invoke it.
                // A failure is reported by commit(), not here: the suspend below closes this
                // worker's phase, and the failure belongs to the mailbox phase that surfaces it.
                if (replay) {
                    task.getRunnerContext().getTimerOperations().addAll(state.getTimerOperations());
                    MemoryUpdateReplayer.replay(
                            task.getRunnerContext().getShortTermMemory(),
                            state.getShortTermMemoryUpdates());
                    MemoryUpdateReplayer.replay(
                            task.getRunnerContext().getSensoryMemory(),
                            state.getSensoryMemoryUpdates());
                    result =
                            task
                            .new ActionTaskResult(
                                    true, completedActionOutputEvents(task, state), null);
                } else {
                    if (lifecyclePrepared) {
                        notifyActionStarted(task);
                        if (submittedTask == null) {
                            // RocksDB serializes on put: persist the started flag before an async
                            // handoff, rather than relying on the heap backend's live reference.
                            stateManager.addInFlightActionTask(taskIndex, task);
                        }
                    }
                    try {
                        if (task instanceof JavaActionTask) {
                            ((JavaActionTask) task).setEventSerializer(eventSerializer);
                        }
                        result =
                                task.invoke(
                                        getRuntimeContext().getUserCodeClassLoader(),
                                        pythonBridge.getPythonActionExecutor());
                    } catch (Throwable actionFailure) {
                        // Both writes below go through the shared context, so a worker that no
                        // longer holds the execution lock must make neither: shutdown can interrupt
                        // re-acquisition before the caller context is restored, and a handoff that
                        // raises a framework fault may have left the context bound to another task.
                        if (!parallelExecutionLock.isHeldByCurrentThread()) {
                            throw actionFailure;
                        }
                        if (task.isSubgraphEvent()
                                && contextManager
                                        .getSubgraphCalls()
                                        .get(((SubgraphEvent) task.event).getInvocationId())
                                        .capturesActionFailure(actionFailure)) {
                            // Journal the terminal failure before completing the call. Root
                            // replay must not reinterpret a completed failed child as a
                            // successful empty graph.
                            SubgraphEvent envelope = (SubgraphEvent) task.event;
                            LOG.warn(
                                    "Action {} failed in subgraph {}",
                                    task.action.getName(),
                                    envelope.getInvocationId(),
                                    actionFailure);
                            result =
                                    task
                                    .new ActionTaskResult(
                                            true,
                                            List.of(
                                                    new SubgraphEvent(
                                                            envelope.getInvocationId(),
                                                            new SubgraphFailureEvent(actionFailure),
                                                            false)),
                                            null);
                        } else {
                            try {
                                task.getRunnerContext().discardMemoryObservation();
                            } catch (Throwable discardFailure) {
                                if (discardFailure != actionFailure) {
                                    actionFailure.addSuppressed(discardFailure);
                                }
                            }
                            throw actionFailure;
                        }
                    }
                }
            } catch (Throwable t) {
                failure = t;
                if (CancellationUtils.isInterruption(t)) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                // Close this work's execution phase before the lock is handed back, so it pairs
                // with the preparation commit() re-emits instead of leaking into it.
                if (parallelExecutionLock.isHeldByCurrentThread()
                        && lifecyclePrepared
                        && contextManager.isLifecycleActive(actionTask)) {
                    try {
                        suspendParallelAction(actionTask);
                    } catch (Throwable transferFailure) {
                        // The body's failure came first and is why this task failed at all, so it
                        // stays primary and the cleanup failure is suppressed -- the ordering
                        // try-with-resources gives a close() failure.
                        if (failure == null) {
                            failure = transferFailure;
                        } else if (failure != transferFailure) {
                            failure.addSuppressed(transferFailure);
                        }
                    }
                }
            }
        }

        @Override
        public boolean isDone() {
            return result != null || failure != null;
        }

        @Override
        public void commit() throws Exception {
            parallelExecutionLock.checkReentrant();
            try {
                if (failure != null) {
                    if (actionTask != null) {
                        builtInMetrics.markInputRunFailed(
                                actionTask.getTraceContext().getInputRunId());
                    }
                    throw failure;
                }
                // Reopen the phase execute() closed before handing the lock back. This also rebinds
                // the shared context and Flink key per head, which the commit drain needs: it walks
                // a whole key group, so a head must not inherit the previous head's binding.
                resumeParallelAction(key, actionTask);
                checkState(result != null, "Action task completion result must not be null.");
                // On this engine an action always finishes in one invoke (the base executor runs
                // durableExecuteAsync inline); an unfinished result would mean the Loom overlay or
                // a non-Java task leaked in — fail fast rather than run an untested branch.
                checkState(
                        result.isFinished(),
                        "Parallel-engine action did not finish in one invoke: %s",
                        actionTask.action.getName());

                contextManager.removeContexts(actionTask);
                durableExecManager.removeDurableContext(actionTask);

                if (!replayCompletedAction) {
                    if (lifecyclePrepared) {
                        notifyActionFinishing(actionTask);
                    }
                    for (Event emitted : result.getOutputEvents()) {
                        if (emitted.getOccurrenceId() == null) {
                            actionTask.getRunnerContext().assignOutputIdentity(emitted);
                        }
                    }
                    actionTask
                            .getRunnerContext()
                            .resolveTimerOperations(
                                    timerService.currentProcessingTime(),
                                    actionTask.getTraceContext(),
                                    actionTask.event.getSourceTimestamp(),
                                    RuntimeIdentity.deriveActionExecutionId(
                                            actionTask.event, actionTask.action.getName()));
                    durableExecManager.maybePersistTaskResult(
                            key,
                            sequenceNumber,
                            actionTask.action,
                            actionTask.event,
                            actionTask.getRunnerContext(),
                            result);
                    if (lifecyclePrepared) {
                        notifyActionFinished(actionTask);
                    }
                } else if (lifecyclePrepared) {
                    // Reported here rather than where execute() detects the replay: that phase was
                    // closed by its suspend, and the resume above reopened the one this terminal
                    // callback belongs to, which would otherwise get none.
                    notifyActionReused(actionTask);
                }

            } catch (Throwable t) {
                if (lifecyclePrepared && actionTask != null) {
                    notifyActionFailed(actionTask, t);
                }
                throw new ActionTaskExecutionException("Failed to execute action task", t);
            }

            for (Event actionOutputEvent : result.getOutputEvents()) {
                try {
                    if (actionOutputEvent instanceof SubgraphEvent) {
                        // A call event goes to its own graph over the independent dependent
                        // channel: the root FIFO would let this task's waiting caller block the
                        // very commits that complete the graph it is waiting for.
                        dispatchParallelSubgraphEvent(
                                actionTask,
                                (SubgraphEvent) actionOutputEvent,
                                recordIndex,
                                taskIndex);
                    } else {
                        processActionOutputEvent(key, contextKey, actionOutputEvent, actionTask);
                    }
                } catch (Throwable t) {
                    // Mirror the serial kick-mail wrapper (tryProcessActionTaskForKey): surface
                    // output-event processing failures as ActionTaskExecutionException so callers
                    // observe a uniform cause. The action itself already finished, so it is not
                    // reported failed.
                    throw new ActionTaskExecutionException("Failed to execute action task", t);
                }
            }

            if (actionTask.isSubgraphEvent()) {
                contextManager
                        .getSubgraphCalls()
                        .get(((SubgraphEvent) actionTask.event).getInvocationId())
                        .completeAction();
            }
            if (lifecyclePrepared) {
                // Scope-aware: an action inside a graph call reports to that call's metrics.
                actionTask
                        .getRunnerContext()
                        .getBuiltInMetrics()
                        .markActionExecuted(actionTask.action.getName());
            }
            applyActionStateUpdates(actionTask);
            if (submittedTask == null) {
                stateManager.removeInFlightActionTask(taskIndex);
            }
        }

        @Override
        public void finishGroup(@Nullable ParallelExecutionTask lastCommitted) throws Exception {
            if (lastCommitted != null) {
                Work committed = (Work) lastCommitted;
                maybeFinishCurrentInput(
                        key, committed.actionTask.getTraceContext().getInputRunId());
            }
        }
    }

    @VisibleForTesting
    DurableExecutionManager getDurableExecutionManager() {
        return durableExecManager;
    }

    @VisibleForTesting
    EventRouter<IN, OUT> getEventRouter() {
        return eventRouter;
    }

    @VisibleForTesting
    OperatorStateManager getOperatorStateManager() {
        return stateManager;
    }

    @VisibleForTesting
    ParallelExecutionCoordinator getExecutionCoordinator() {
        return executionCoordinator;
    }

    /** Failed to execute Action task. */
    public static class ActionTaskExecutionException extends Exception {
        public ActionTaskExecutionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** An active agent run and its scheduling order for continuation-based execution. */
    private static final class ActiveRun {
        /** Root Event identity used to track runs triggered by the pending watermark. */
        private final String eventId;

        /** Processing-start order of the input that started this run. */
        private final long recordIndex;

        /** Next Action index used to order asynchronous work within this run. */
        private long nextTaskIndex;

        private ActiveRun(long recordIndex, String eventId) {
            this.recordIndex = recordIndex;
            this.eventId = eventId;
        }
    }
}
