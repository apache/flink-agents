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
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.context.TimerMode;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.api.trace.TraceRecords;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.plan.subagent.InternalSubagentPlans;
import org.apache.flink.agenticstreams.plan.utils.CancellationUtils;
import org.apache.flink.agenticstreams.runtime.JavaMCPResourceDiscovery;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateKeyEncoder;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateStore;
import org.apache.flink.agenticstreams.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agenticstreams.runtime.async.ContinuationContext;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl.ExecutionReportingContext;
import org.apache.flink.agenticstreams.runtime.lifecycle.ComponentExecutionListener;
import org.apache.flink.agenticstreams.runtime.lifecycle.PythonTaskLifecycleListener;
import org.apache.flink.agenticstreams.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agenticstreams.runtime.memory.Mem0LongTermMemory;
import org.apache.flink.agenticstreams.runtime.memory.MemoryEventBuilder;
import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl;
import org.apache.flink.agenticstreams.runtime.metrics.BuiltInMetrics;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.operator.ActionTaskContextManager.ActionTaskContexts;
import org.apache.flink.agenticstreams.runtime.operator.parallel.ParallelExecutionCoordinator;
import org.apache.flink.agenticstreams.runtime.operator.parallel.ParallelExecutionLock;
import org.apache.flink.agenticstreams.runtime.operator.parallel.ParallelExecutionTask;
import org.apache.flink.agenticstreams.runtime.python.operator.PythonActionTask;
import org.apache.flink.agenticstreams.runtime.python.resource.PythonRuntimeResource;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agenticstreams.runtime.subagent.InternalSubagentSetup;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphFailureEvent;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.agenticstreams.runtime.timer.GuardedProcessingTimeService;
import org.apache.flink.agenticstreams.runtime.timer.TimerOperation;
import org.apache.flink.agenticstreams.runtime.tracelog.AgentRunTrace;
import org.apache.flink.agenticstreams.runtime.tracelog.ExecutionTime;
import org.apache.flink.agenticstreams.runtime.tracelog.TraceLogWriter;
import org.apache.flink.agenticstreams.runtime.tracelog.TraceTaskLifecycleListener;
import org.apache.flink.agenticstreams.runtime.utils.EventUtil;
import org.apache.flink.agenticstreams.runtime.utils.RuntimeIdentity;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.api.common.operators.MailboxExecutor;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.api.common.typeutils.base.StringSerializer;
import org.apache.flink.runtime.checkpoint.CheckpointOptions;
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
import org.apache.flink.streaming.runtime.watermarkstatus.WatermarkStatus;
import org.apache.flink.util.ExceptionUtils;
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

import static org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions.JOB_IDENTIFIER;
import static org.apache.flink.agenticstreams.plan.actions.Utils.requiredVersions;
import static org.apache.flink.agenticstreams.plan.actions.Utils.supportAsync;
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
 *
 * <p>The serial mailbox runs {@link ActionExecution#bind}, {@link ActionExecution#execute} and
 * {@link ActionExecution#commit} in one pass. In parallel execution, {@link Work#execute} binds and
 * executes the task on a worker and {@link Work#commit} commits it on the mailbox.
 */
public class ActionExecutionOperator<IN, OUT> extends AbstractStreamOperator<OUT>
        implements OneInputStreamOperator<IN, OUT>, BoundedOneInput, Triggerable<Object, String> {

    private static final long serialVersionUID = 1L;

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
        // Match the name, function and triggers across checkpoint restores.
        return INTERNAL_NOOP_INPUT_ACTION.equals(action);
    }

    public static final class InternalNoopInputAction {
        public static void run(Event event, RunnerContext ctx) {}

        private InternalNoopInputAction() {}
    }

    static boolean shouldEnableParallelExecutionWithoutCoroutine(
            AgentPlan agentPlan, boolean continuationSupported) {
        return !continuationSupported
                && agentPlan.getConfig().get(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED)
                && agentPlan.getActions().values().stream()
                        .allMatch(action -> action.getExec() instanceof JavaFunction)
                && (resourcesRequiringPython(agentPlan).isEmpty() || supportAsync());
    }

    /**
     * Rejects a child plan this engine cannot run: a worker cannot execute a Python action at all,
     * and a Python-owned resource needs the cross-language async support {@link
     * #shouldEnableParallelExecutionWithoutCoroutine} screens only the root plan for.
     */
    static void checkChildPlansForParallelEngine(AgentPlan agentPlan) {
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
                List<String> pythonResources = resourcesRequiringPython(child.get());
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
                checkChildPlansForParallelEngine(child.get());
            }
        }
    }

    /** Resources that may enter the Python interpreter during parallel execution. */
    private static List<String> resourcesRequiringPython(AgentPlan agentPlan) {
        return agentPlan.getResourceProviders().values().stream()
                .flatMap(providersByName -> providersByName.values().stream())
                .filter(PythonBridgeManager::resourceRequiresPython)
                .map(ResourceProvider::getName)
                .collect(Collectors.toList());
    }

    private final AgentPlan agentPlan;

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

    /** Mailbox-owned IDLE transition waiting for admitted runs and their watermarks to drain. */
    private transient boolean pendingIdle;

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
    private final boolean shortTermMemorySnapshotOnRunStart;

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
                                runWithLockForParallelEngine(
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
        this.shortTermMemorySnapshotOnRunStart =
                Boolean.TRUE.equals(
                        agentPlan.getConfig().get(ShortTermMemoryOptions.SNAPSHOT_ON_RUN_START));
        OperatorUtils.setChainStrategy(this, ChainingStrategy.ALWAYS);
    }

    @Override
    public void setup(
            StreamTask<?, ?> containingTask,
            StreamConfig config,
            Output<StreamRecord<OUT>> output) {
        super.setup(containingTask, config, output);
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
        pythonBridge = new PythonBridgeManager();
        mailboxProcessor = getMailboxProcessor();
        resourceCache =
                new ResourceCache(
                        agentPlan,
                        getRuntimeContext().getUserCodeClassLoader(),
                        pythonBridge::getPythonInterpreterManager,
                        this::isResourceInitializationThread);
        JavaMCPResourceDiscovery.discoverJavaMCPResources(
                agentPlan.getResourceProviders(), resourceCache);

        metricGroup = new FlinkAgentsMetricGroupImpl(getMetricGroup());
        builtInMetrics = new BuiltInMetrics(metricGroup, agentPlan);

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
            checkChildPlansForParallelEngine(agentPlan);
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
                eventSerializer,
                usesBatchExecutionKeyedStateBackend);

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

        resourceCache.validateToolHookBindings();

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
                        eventSerializer,
                        usesBatchExecutionKeyedStateBackend);

        traceLogWriter.open(getRuntimeContext(), builtInMetrics);

        // Initialize user event listeners from configuration
        eventRouter.initEventListeners(getRuntimeContext());

        // Rebuild scheduling for this subtask's restored key range during open. The checkpoint
        // preserves task state, and each engine recreates the corresponding work.
        if (parallelExecutionWithoutCoroutineEnabled) {
            runWithLockForParallelEngine(this::tryResumeProcessActionTasks);
        } else {
            tryResumeProcessActionTasks();
        }
    }

    @Override
    public void processWatermark(Watermark mark) throws Exception {
        if (parallelExecutionWithoutCoroutineEnabled) {
            runWithLockForParallelEngine(() -> processWatermarkInternal(mark));
        } else {
            processWatermarkInternal(mark);
        }
    }

    private void processWatermarkInternal(Watermark mark) throws Exception {
        eventRouter.getKeySegmentQueue().addWatermark(mark);
        processPendingWatermarks();
    }

    @Override
    public void processWatermarkStatus(WatermarkStatus status) throws Exception {
        if (status.isIdle() && inFlightInputRecords > 0) {
            // Flink's network output drops watermarks after IDLE.
            pendingIdle = true;
        } else if (status.isActive() && pendingIdle) {
            // Downstream never saw IDLE, so it is still active.
            pendingIdle = false;
        } else {
            super.processWatermarkStatus(status);
        }
    }

    /** Advances event time after earlier inputs finish, then waits for the triggered runs. */
    private void processPendingWatermarks() throws Exception {
        if (processingWatermarks) {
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
                    if (pendingIdle && inFlightInputRecords == 0) {
                        pendingIdle = false;
                        super.processWatermarkStatus(WatermarkStatus.IDLE);
                    }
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
                            runWithLockForParallelEngine(this::checkDueEventTimers);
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
            runWithLockForParallelEngine(
                    () -> {
                        // Soft backpressure BEFORE establishing the key: yields may change the
                        // current key, so the record's key is set after the last yield. Release
                        // around yield (non-reentrant lock); re-acquire in finally for the outer
                        // release.
                        while (inFlightInputRecords >= maxInFlightInputRecords) {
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
            while (inFlightInputRecords >= maxInFlightInputRecords) {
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
            ActiveRun activeRun =
                    checkNotNull(activeRuns.get(key), "Timer owner run is not active");
            try {
                TraceContext owner = registration.restoreOwnerContext();
                boolean idle = !stateManager.hasMoreActionTasks();
                processEvent(
                        key,
                        owner.getBusinessKey(),
                        event,
                        actionOutputEventTraceContext(owner, event),
                        false);
                stateManager.getTimerRegistrations().remove(timer.getNamespace());
                // Start mailbox scheduling only if processEvent added tasks to an empty queue;
                // the parallel engine already schedules them in processEvent.
                if (!parallelExecutionWithoutCoroutineEnabled
                        && idle
                        && stateManager.hasMoreActionTasks()) {
                    mailboxExecutor.submit(
                            () -> processActionTaskForSerialEngine(key, owner.getBusinessKey()),
                            "process timer action task");
                }
                maybeFinishCurrentInput(key);
            } catch (Throwable failure) {
                abortActiveRun(key, activeRun, failure);
                throw failure;
            }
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
        final ActiveRun activeRun;
        try {
            contextKey = resolveContextKey(key);
            activeRun = startActiveRun(key, contextKey, inputEvent);
        } catch (Exception e) {
            builtInMetrics.markInputEventFailed(inputEvent);
            throw e;
        }
        try {
            TraceContext eventTraceContext =
                    TraceContext.forEvent(
                            activeRun.traceContext,
                            inputEvent.getType(),
                            inputEvent.getId().toString(),
                            null,
                            null);
            processEvent(key, contextKey, inputEvent, eventTraceContext, true);
        } catch (Throwable failure) {
            abortActiveRun(key, activeRun, failure);
            throw failure;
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
            String contextKey, Event outputEvent, ActionTask actionTask) throws Exception {
        processEvent(
                actionTask.getKey(),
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
        eventRouter.notifyEventProcessed(event, eventTraceContext);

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
            if (rootEvent) {
                stateManager.addProcessingKey(key);
                stateManager.initOrIncSequenceNumber();
                assignRootOccurrenceId(key, event);
                // Establish the record bracket before any worker can be dispatched.
                notifyRecordStart(key);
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
            } else if (rootEvent && parallelExecutionWithoutCoroutineEnabled) {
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

        if (rootEvent && !parallelExecutionWithoutCoroutineEnabled) {
            // The mailbox drives the serial engine. Parallel workers already have their permits.
            mailboxExecutor.submit(
                    () -> processActionTaskForSerialEngine(key, contextKey), "process action task");
        }
    }

    // --- Serial engine ---

    /** The mailbox executes and commits one task before scheduling the next one. */
    private void processActionTaskForSerialEngine(Object key, String contextKey) {
        ActiveRun activeRun = activeRuns.get(key);
        if (activeRun == null) {
            return;
        }
        try {
            setCurrentKey(key);
            ActionTask task = pollNextActionTask();
            if (task == null) {
                maybeFinishCurrentInput(key);
                return;
            }

            ActionExecution execution = new ActionExecution(task, contextKey, null);
            // Check before binding so resumed actions keep their original priority.
            boolean firstDispatch =
                    !contextManager.hasContexts(task)
                            || !contextManager.hasContinuationContext(task);
            execution.bind();
            setPriorityForSerialEngine(execution, firstDispatch);
            execution.execute();
            execution.commit();
            if (!execution.result.isFinished()) {
                transferToSuccessorForSerialEngine(execution);
            }

            if (stateManager.hasMoreActionTasks()) {
                mailboxExecutor.submit(
                        () -> processActionTaskForSerialEngine(key, contextKey),
                        "process action task");
            } else if (execution.result.isFinished()) {
                maybeFinishCurrentInput(key);
            }
        } catch (Throwable t) {
            // MailboxExecutor.submit() stores task failures in its Future. Catch Throwable and
            // rethrow via execute() so Errors fail the task instead of leaving the key in-flight.
            rethrowInputRunFailureInMailbox(key, activeRun, t);
        }
    }

    private void setPriorityForSerialEngine(ActionExecution execution, boolean firstDispatch) {
        ContinuationContext context = contextManager.getContinuationContext(execution.task);
        if (!firstDispatch || context == null) {
            return;
        }
        ActiveRun activeRun = activeRuns.get(execution.task.getKey());
        if (activeRun != null) {
            context.setPriority(activeRun.recordIndex, activeRun.nextTaskIndex++);
        }
    }

    private void transferToSuccessorForSerialEngine(ActionExecution execution) throws Exception {
        try {
            Optional<ActionTask> generatedTask = execution.result.getGeneratedActionTask();
            checkState(generatedTask.isPresent(), "Action task yielded without a successor.");
            ActionTask successor = generatedTask.get();
            contextManager.transferContexts(
                    execution.task, successor, execution.contexts, execution.durableContext);
            notifyActionTransferred(execution.task, successor);
            enqueueActionTask(successor);
        } catch (Throwable failure) {
            execution.reportFailure(failure);
            throw failure;
        }
    }

    private void rethrowInputRunFailureInMailbox(
            Object key, @Nullable ActiveRun activeRun, Throwable cause) {
        ActionTaskExecutionException failure = inputRunFailure(key, activeRun, cause);
        mailboxExecutor.execute(
                () -> ExceptionUtils.rethrow(failure), "throw exception in mailbox");
    }

    private ActionTaskExecutionException inputRunFailure(
            Object key, @Nullable ActiveRun activeRun, Throwable failure) {
        abortActiveRun(key, activeRun, failure);
        return new ActionTaskExecutionException("Failed to execute action task", failure);
    }

    private void maybeFinishCurrentInput(Object key) throws Exception {
        setCurrentKey(key);
        ActiveRun activeRun = activeRuns.get(key);
        if (activeRun == null
                || stateManager.hasMoreActionTasks()
                || (parallelExecutionWithoutCoroutineEnabled
                        && executionCoordinator.hasOutstanding(key))) {
            return;
        }
        try {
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
            stateManager.clearAgentRunTrace();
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
            completeActiveRun(finishedRun);
        } catch (Throwable failure) {
            abortActiveRun(key, activeRun, failure);
            throw failure;
        }
        Event pendingInputEvent = pollNextPendingInputEvent();
        if (pendingInputEvent != null) {
            processInputEvent(key, pendingInputEvent);
        }
        processPendingWatermarks();
    }

    // --- Shared action execution and commit ---

    /** Binds, executes and commits one scheduled action task. */
    private final class ActionExecution {
        private final ActionTask task;
        private final String contextKey;
        private final boolean reportsLifecycle;
        // Only parallel roots own an in-flight entry. Dependents inherit their caller's priority.
        @Nullable private final Long inFlightTaskIndex;

        private ActionTaskContexts contexts;
        @Nullable private RunnerContextImpl.DurableExecutionContext durableContext;
        private long sequenceNumber;
        @Nullable private ActionState replayState;
        private ActionTask.ActionTaskResult result;

        private ActionExecution(
                ActionTask task, String contextKey, @Nullable Long inFlightTaskIndex) {
            this.task = task;
            this.contextKey = contextKey;
            this.reportsLifecycle = !isInternalNoopInputAction(task.action);
            this.inFlightTaskIndex = inFlightTaskIndex;
        }

        private void bind() throws Exception {
            Runnable threadCheck;
            ThrowingRunnable<Exception> bootstrapDispatcher;
            if (parallelExecutionWithoutCoroutineEnabled) {
                threadCheck = parallelExecutionLock::checkReentrant;
                bootstrapDispatcher = bootstrapDispatcherForParallelEngine(this);
            } else {
                threadCheck = ActionExecutionOperator.this::checkMailboxThread;
                bootstrapDispatcher = null;
            }
            contexts =
                    contextManager.createAndSetRunnerContext(
                            task,
                            contextKey,
                            agentPlan,
                            resourceCache,
                            metricGroup,
                            jobIdentifier,
                            threadCheck,
                            bootstrapDispatcher,
                            stateManager::createMemoryContext,
                            pythonBridge.getPythonRunnerContext(),
                            ltm,
                            ActionExecutionOperator.this::createExecutionReportingContext);
        }

        /** Invokes the bound action or replays its persisted result. */
        private void execute() throws Exception {
            try {
                if (reportsLifecycle) {
                    notifyActionPrepared(task);
                }
                sequenceNumber = stateManager.getSequenceNumber();
                ActionState state =
                        durableExecManager.maybeGetActionState(
                                task.getKey(), sequenceNumber, task.action, task.event);
                if (state != null && state.isCompleted()) {
                    // Keep the saved writes until this Action's turn to commit. Earlier
                    // commits in this run may change the paths that these writes target.
                    replayState = state;
                    LOG.debug(
                            "Skipping already completed action: {} for key: {}",
                            task.action.getName(),
                            task.getKey());
                    List<Event> outputs = completedActionOutputEvents(state);
                    result = task.new ActionTaskResult(true, outputs, null);
                    task.getRunnerContext().getTimerOperations().addAll(state.getTimerOperations());
                    return;
                }

                initializeDurableContext(state);
                if (reportsLifecycle) {
                    notifyActionStarted(task);
                    // RocksDB serializes on put. Save the started flag before releasing the lock.
                    persistInFlightRoot();
                }
                result = invokeActionBody();
            } catch (Throwable failure) {
                // Worker failures are reported on the mailbox after restoring the task's bindings.
                if (!parallelExecutionWithoutCoroutineEnabled) {
                    reportFailure(failure);
                }
                throw failure;
            }
        }

        /**
         * A suspended Action keeps its Memory context and can dispatch subgraph bootstraps.
         *
         * <p>The mailbox validates keyed Memory writes before recording a new completion or reusing
         * a saved one. In the same turn it dispatches the Action's output, publishes the prepared
         * writes and applies timer operations.
         */
        private void commit() throws Exception {
            ThrowingRunnable<Exception> commitMemory;
            try {
                contextManager.removeContexts(task);
                durableExecManager.removeDurableContext(task);
                if (!result.isFinished()) {
                    // Bootstraps dispatched on yield are part of the caller's invocation.
                    assignOutputIdentities();
                    dispatchActionOutputEvents();
                    return;
                }

                commitMemory = prepareMemory();
                if (replayState == null) {
                    commitActionResult();
                } else if (reportsLifecycle) {
                    notifyActionReused(task);
                }
            } catch (Throwable failure) {
                reportFailure(failure);
                throw failure;
            }

            // Completed actions report output and retirement failures at the input level.
            dispatchActionOutputEvents();
            retireAction(commitMemory);
        }

        /**
         * Actions with a Memory scope write directly to the stores shared by their invocation. All
         * other Actions prepare their live or saved writes against the current keyed state.
         */
        private ThrowingRunnable<Exception> prepareMemory() throws Exception {
            RunnerContextImpl context = task.getRunnerContext();
            var call = context.getSubgraphInvocation();
            var scope = call == null ? null : call.getMemoryScope();
            if (scope != null) {
                // Live writes are already visible within the call. Replay restores that local view.
                if (replayState != null) {
                    MemoryObjectImpl.applyUpdates(
                            scope.getSensoryMemStore(), replayState.getSensoryMemoryUpdates());
                    MemoryObjectImpl.applyUpdates(
                            scope.getShortTermMemStore(), replayState.getShortTermMemoryUpdates());
                }
                return () -> {};
            }

            if (replayState != null) {
                return stateManager.prepareMemoryCommit(
                        replayState.getSensoryMemoryUpdates(),
                        replayState.getShortTermMemoryUpdates());
            }
            var memory = context.getMemoryContext();
            return stateManager.prepareMemoryCommit(
                    memory.getSensoryMemoryUpdates(), memory.getShortTermMemoryUpdates());
        }

        private void persistInFlightRoot() throws Exception {
            if (inFlightTaskIndex != null) {
                stateManager.addInFlightActionTask(inFlightTaskIndex, task);
            }
        }

        private void reportFailure(Throwable failure) {
            if (reportsLifecycle) {
                notifyActionFailed(task, failure);
            }
        }

        private void initializeDurableContext(@Nullable ActionState state) throws Exception {
            if (state == null) {
                durableExecManager.maybeInitActionState(
                        task.getKey(), sequenceNumber, task.action, task.event);
                state =
                        durableExecManager.maybeGetActionState(
                                task.getKey(), sequenceNumber, task.action, task.event);
            }
            durableExecManager.setupDurableExecutionContext(task, state, sequenceNumber);
            durableContext = task.getRunnerContext().getDurableExecutionContext();
        }

        private List<Event> completedActionOutputEvents(ActionState actionState) {
            String invocationId =
                    task.isSubgraphEvent() ? ((SubgraphEvent) task.event).getInvocationId() : null;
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

        private ActionTask.ActionTaskResult invokeActionBody() throws Exception {
            try {
                if (task instanceof JavaActionTask) {
                    ((JavaActionTask) task).setEventSerializer(eventSerializer);
                }
                return task.invoke(
                        getRuntimeContext().getUserCodeClassLoader(),
                        pythonBridge.getPythonActionExecutor());
            } catch (Throwable actionFailure) {
                // Capturing a subgraph outcome or discarding observations on a worker requires
                // both the execution lock and the task's active runner binding.
                if (parallelExecutionWithoutCoroutineEnabled
                        && (!parallelExecutionLock.isHeldByCurrentThread()
                                || !contexts.workerContextActive)) {
                    throw actionFailure;
                }
                if (task.isSubgraphEvent()) {
                    SubgraphEvent envelope = (SubgraphEvent) task.event;
                    if (contextManager
                            .getSubgraphCalls()
                            .get(envelope.getInvocationId())
                            .capturesActionFailure(actionFailure)) {
                        // Journal the terminal failure before completing the call. Root replay
                        // must not reinterpret a completed failed child as a successful empty
                        // graph.
                        LOG.warn(
                                "Action {} failed in subgraph {}",
                                task.action.getName(),
                                envelope.getInvocationId(),
                                actionFailure);
                        return task
                        .new ActionTaskResult(
                                true,
                                List.of(
                                        new SubgraphEvent(
                                                envelope.getInvocationId(),
                                                new SubgraphFailureEvent(actionFailure),
                                                false)),
                                null);
                    }
                }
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

        private void commitActionResult() throws Exception {
            RunnerContextImpl context = task.getRunnerContext();
            if (reportsLifecycle) {
                notifyActionFinishing(task);
            }
            context.resolveTimerOperations(
                    timerService.currentProcessingTime(),
                    task.getTraceContext(),
                    task.event.getSourceTimestamp(),
                    RuntimeIdentity.deriveActionExecutionId(task.event, task.action.getName()));
            assignOutputIdentities();
            durableExecManager.maybePersistTaskResult(
                    task.getKey(), sequenceNumber, task.action, task.event, context, result);
            if (reportsLifecycle) {
                notifyActionFinished(task);
            }
        }

        private void assignOutputIdentities() {
            for (Event emitted : result.getOutputEvents()) {
                if (emitted.getOccurrenceId() == null) {
                    task.getRunnerContext().assignOutputIdentity(emitted);
                }
            }
        }

        private void dispatchActionOutputEvents() throws Exception {
            for (Event event : result.getOutputEvents()) {
                if (event instanceof SubgraphEvent) {
                    dispatchSubgraphEvent((SubgraphEvent) event);
                } else {
                    processActionOutputEvent(contextKey, event, task);
                }
            }
        }

        private void dispatchSubgraphEvent(SubgraphEvent envelope) throws Exception {
            TraceContext trace = actionOutputEventTraceContext(task.getTraceContext(), envelope);
            eventRouter.notifyEventProcessed(envelope, trace);
            SubgraphInvocation<?> call =
                    contextManager.getSubgraphCalls().get(envelope.getInvocationId());
            List<Action> actions = call.dispatch(envelope.getDelegate());
            if (parallelExecutionWithoutCoroutineEnabled) {
                validateSubgraphActionsForParallelEngine(actions);
            }
            for (Action action : actions) {
                ActionTask child =
                        createActionTask(task.getKey(), action, envelope, sequenceNumber, trace);
                if (parallelExecutionWithoutCoroutineEnabled) {
                    submitDependentTaskForParallelEngine(
                            child, contexts.requireContinuationContext());
                } else {
                    stateManager.addActionTask(child);
                }
            }
        }

        private void retireAction(ThrowingRunnable<Exception> commitMemory) throws Exception {
            if (task.isSubgraphEvent()) {
                contextManager
                        .getSubgraphCalls()
                        .get(((SubgraphEvent) task.event).getInvocationId())
                        .completeAction();
            }
            RunnerContextImpl context = task.getRunnerContext();
            commitMemory.run();
            applyTimerOperations(context.getTimerOperations(), task.getTraceContext());
        }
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
        //  - If the user set it via AgentExecutionOptions.JOB_IDENTIFIER, use that.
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
            runWithLockForParallelEngine(() -> snapshotStateInternal(context));
        } else {
            snapshotStateInternal(context);
        }
    }

    private void snapshotStateInternal(StateSnapshotContext context) throws Exception {
        durableExecManager.snapshotState(getKeyedStateBackend(), context.getCheckpointId());

        super.snapshotState(context);
    }

    @Override
    public void notifyCheckpointComplete(long checkpointId) throws Exception {
        if (parallelExecutionWithoutCoroutineEnabled) {
            runWithLockForParallelEngine(() -> notifyCheckpointCompleteInternal(checkpointId));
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
            runWithLockForParallelEngine(() -> notifyCheckpointAbortedInternal(checkpointId));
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

    private boolean isResourceInitializationThread() {
        // Startup runs on the mailbox thread before parallel action processing begins.
        return mailboxProcessor.isMailboxThread()
                || (parallelExecutionLock != null && parallelExecutionLock.isHeldByCurrentThread());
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
        addTaskLifecycleListener(new TraceTaskLifecycleListener(this::observeTraceRecord));
    }

    /**
     * Creates call reporting context for one Action execution. Complete observations reach the
     * built-in metrics and writer first, followed by registered listeners.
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
                    metricListener.onExecutionReported(record);
                    traceLogWriter.appendAndFlush(record);
                });
        listeners.addAll(componentExecutionListeners);
        return new ExecutionReportingContext(actionTask.getTraceContext(), listeners);
    }

    private void observeTraceRecord(TraceRecord record) {
        builtInMetrics.markExecutionRecord(record);
        traceLogWriter.appendAndFlush(record);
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
        // A listener can change the event and invalidate its task's map entry.
        checkState(
                contextManager.hasContexts(task),
                "Action task lost its context during preparation.");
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
        ActiveRun activeRun = activeRuns == null ? null : activeRuns.get(key);
        String parentExecutionId =
                activeRun == null ? null : activeRun.traceContext.getExecutionId();
        TraceContext actionTraceContext =
                TraceContext.forAction(
                        eventTraceContext,
                        parentExecutionId,
                        action.getName(),
                        event.getId().toString());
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

        Map<Object, String> ownedContextKeys = new LinkedHashMap<>();
        Iterable<Object> keys = stateManager.getProcessingKeys();
        if (keys != null) {
            int maxParallelism = getRuntimeContext().getTaskInfo().getMaxNumberOfParallelSubtasks();
            KeyGroupRange currentSubtaskKeyGroupRange =
                    stateManager.getCurrentSubtaskKeyGroupRange(
                            maxParallelism, getRuntimeContext());
            for (Object key : keys) {
                if (!stateManager.isKeyOwnedByCurrentSubtask(
                                key, maxParallelism, currentSubtaskKeyGroupRange)
                        || ownedContextKeys.containsKey(key)) {
                    continue;
                }
                setCurrentKey(key);
                String contextKey = resolveContextKey(key);
                startActiveRun(key, contextKey, null);
                ownedContextKeys.put(key, contextKey);
            }
            stateManager.replaceProcessingKeys(new ArrayList<>(ownedContextKeys.keySet()));
            // Each recovered key has one active input record occupying in-flight budget; queued
            // pending records for these keys are added below.
            inFlightInputRecords = ownedContextKeys.size();
        }

        stateManager.forEachActionTaskKey(
                getKeyedStateBackend(),
                (key, state) -> {
                    ActiveRun activeRun = activeRuns.get(key);
                    String parentExecutionId =
                            activeRun == null ? null : activeRun.traceContext.getExecutionId();
                    List<ActionTask> rootTasks = new ArrayList<>();
                    for (ActionTask task : state.get()) {
                        if (!task.isSubgraphEvent()) {
                            task.restartExecution(parentExecutionId);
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
                        if (!isInternalNoopInputAction(actionTask.action)) {
                            builtInMetrics.restoreActionTask(actionTask.getTraceContext());
                        }
                    }
                });

        for (Map.Entry<Object, String> entry : ownedContextKeys.entrySet()) {
            Object key = entry.getKey();
            String contextKey = entry.getValue();
            setCurrentKey(key);
            recoveringTimerKeys.add(key);
            eventRouter.getKeySegmentQueue().addKeyToLastSegment(key);
            // Align with the task-level replay: re-emit the record start for the resumed round
            // so listeners observe a paired start/finished bracket as well. Emitted before
            // either engine dispatches, so no callback for this record can precede it.
            notifyRecordStart(key);
            if (parallelExecutionWithoutCoroutineEnabled) {
                // Restored tasks were never enqueued through processEvent: add one node per
                // queued task; the worker-completion path finishes the input (no kick mail).
                int queued = stateManager.countActionTasks();
                for (int i = 0; i < queued; i++) {
                    executionCoordinator.addTask(key);
                }
                if (queued == 0) {
                    // A checkpoint can capture a run waiting only for timers.
                    // Guard its keyed-state access against other keys' worker Actions.
                    mailboxExecutor.execute(
                            () ->
                                    runWithLockForParallelEngine(
                                            () -> resumeWaitingRunForParallelEngine(key)),
                            "resume waiting run");
                }
            } else {
                mailboxExecutor.submit(
                        () -> processActionTaskForSerialEngine(key, contextKey),
                        "process action task");
            }
        }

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
                    reregisterCurrentKeyTimers();
                });
    }

    // --- Parallel engine ---

    private void runWithLockForParallelEngine(ThrowingRunnable<? extends Exception> action)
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

    /** Resumes a recovered input waiting for timers under the execution lock. */
    private void resumeWaitingRunForParallelEngine(Object key) {
        ActiveRun activeRun = activeRuns.get(key);
        try {
            maybeFinishCurrentInput(key);
        } catch (Throwable t) {
            rethrowInputRunFailureInMailbox(key, activeRun, t);
        }
    }

    /** Reports the transfer while the worker still holds the execution lock. */
    void suspendActionForParallelEngine(ActionTask task, ActionTaskContexts contexts) {
        parallelExecutionLock.checkReentrant();
        checkState(contexts.workerContextActive, "Action is not active.");
        contexts.workerContextActive = false;
        notifyActionTransferred(task, task);
    }

    /** Restores the task's bindings before announcing that the worker can resume. */
    void resumeActionForParallelEngine(Object key, ActionTask task) {
        parallelExecutionLock.checkReentrant();
        ActionTaskContexts contexts = contextManager.restore(key, task);
        contexts.workerContextActive = true;
        notifyActionPrepared(task);
    }

    /** Starts graph calls as they are issued so a waiting worker can receive the result. */
    private ThrowingRunnable<Exception> bootstrapDispatcherForParallelEngine(
            ActionExecution execution) {
        return () -> {
            parallelExecutionLock.checkReentrant();
            ActionTask task = execution.task;
            for (Event event :
                    task.validateOutputEvents(
                            task.getRunnerContext()
                                    .drainEventsAtActionYield(
                                            task.getEvent().getSourceTimestamp()))) {
                execution.dispatchSubgraphEvent((SubgraphEvent) event);
            }
        };
    }

    private static void validateSubgraphActionsForParallelEngine(List<Action> actions) {
        for (Action action : actions) {
            checkState(
                    action.getExec() instanceof JavaFunction,
                    "Parallel graph calls require Java actions, but %s is not.",
                    action.getName());
        }
    }

    /** Dependents commit outside the root FIFO while their caller waits. */
    private void submitDependentTaskForParallelEngine(
            ActionTask child, ContinuationContext continuation) {
        executionCoordinator.addDependentTask(
                new Work(child),
                child.getKey(),
                continuation.getRecordIndex(),
                continuation.getTaskIndex());
    }

    /**
     * Binds and executes an action on a worker and commits it on the mailbox. The coordinator owns
     * ordering and lock acquisition for both stages.
     */
    private final class Work implements ParallelExecutionTask {
        /** A dependent action's task, or {@code null} for a root work that pulls its own. */
        @Nullable private final ActionTask submittedTask;

        private Object key;
        private long recordIndex;
        private long taskIndex;
        private String contextKey;

        @Nullable private ActionExecution execution;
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
                // Pair the FIFO poll with the task index under the worker lock.
                setCurrentKey(key);
                ActionTask task = submittedTask == null ? pollNextActionTask() : submittedTask;
                checkState(task != null, "Action task queue was empty.");
                execution =
                        new ActionExecution(
                                task, contextKey, submittedTask == null ? taskIndex : null);
                execution.persistInFlightRoot();
                execution.bind();
                prepareWorkerContext();
                execution.execute();
            } catch (Throwable t) {
                failure = t;
                if (CancellationUtils.isInterruption(t)) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                transferToMailbox();
            }
        }

        private void prepareWorkerContext() {
            execution.contexts.workerContextActive = true;
            ContinuationContext context = execution.contexts.requireContinuationContext();
            context.setKey(execution.task.getKey());
            context.setActionTask(execution.task);
            context.setPriority(recordIndex, taskIndex);
        }

        private void transferToMailbox() {
            // A worker interrupted while waiting may no longer own the shared runner.
            if (parallelExecutionLock.isHeldByCurrentThread()
                    && execution != null
                    && execution.contexts != null
                    && execution.contexts.workerContextActive
                    && execution.reportsLifecycle) {
                try {
                    suspendActionForParallelEngine(execution.task, execution.contexts);
                } catch (Throwable transferFailure) {
                    recordFailure(transferFailure);
                }
            }
        }

        private void recordFailure(Throwable error) {
            if (failure == null) {
                failure = error;
            } else if (failure != error) {
                failure.addSuppressed(error);
            }
        }

        @Override
        public boolean isDone() {
            return failure != null || (execution != null && execution.result != null);
        }

        @Override
        public void commit() throws Exception {
            parallelExecutionLock.checkReentrant();
            ActiveRun activeRun = activeRuns.get(key);
            try {
                if (execution == null || execution.contexts == null) {
                    throw failure;
                }
                try {
                    restoreForCommit();
                } catch (Throwable error) {
                    execution.reportFailure(error);
                    throw error;
                }
                execution.commit();
                if (execution.inFlightTaskIndex != null) {
                    stateManager.removeInFlightActionTask(execution.inFlightTaskIndex);
                }
            } catch (Throwable t) {
                throw inputRunFailure(key, activeRun, t);
            }
        }

        private void restoreForCommit() throws Exception {
            // Each FIFO commit restores the bindings captured by its worker. These references
            // remain valid across runner switches and changes to the triggering event's hash.
            try {
                contextManager.restore(
                        key, execution.task, execution.contexts, execution.durableContext);
            } catch (Throwable restoreFailure) {
                recordFailure(restoreFailure);
            }
            if (failure != null) {
                ExceptionUtils.rethrowException(failure);
            }
            checkState(
                    execution.result.isFinished(),
                    "Parallel-engine action did not finish in one invoke: %s",
                    execution.task.action.getName());
        }

        @Override
        public void finishGroup(@Nullable ParallelExecutionTask lastCommitted) throws Exception {
            if (lastCommitted != null) {
                ActiveRun activeRun = activeRuns.get(key);
                try {
                    maybeFinishCurrentInput(key);
                } catch (Throwable t) {
                    throw inputRunFailure(key, activeRun, t);
                }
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

    private ActiveRun startActiveRun(Object key, String contextKey, @Nullable Event inputEvent)
            throws Exception {
        AgentRunTrace trace =
                inputEvent != null
                        ? new AgentRunTrace(inputEvent)
                        : stateManager.restoreAgentRunTrace();
        ExecutionTime started = ExecutionTime.now();
        TraceContext traceContext =
                trace.prepareAttempt(contextKey, agentPlan.getAgentName(), started);
        stateManager.setAgentRunTrace(trace);
        String rootEventId = inputEvent != null ? inputEvent.getId().toString() : null;
        ActiveRun activeRun = new ActiveRun(nextRecordIndex++, rootEventId, traceContext, started);
        activeRuns.put(key, activeRun);
        Map<String, Object> attributes =
                shortTermMemorySnapshotOnRunStart && traceLogWriter.isSelected(traceContext)
                        ? captureShortTermMemorySnapshot()
                        : null;
        observeTraceRecord(TraceRecords.started(traceContext, started.timestamp, attributes));
        return activeRun;
    }

    private Map<String, Object> captureShortTermMemorySnapshot() throws Exception {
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
                                "Skipping non-JSON-compatible STM value in agent_run started"
                                        + " snapshot ({})",
                                e.getClass().getSimpleName());
                    }
                }
            }
        }
        return Map.of("shortTermMemory", stm);
    }

    private void completeActiveRun(ActiveRun finishedRun) {
        ExecutionTime end = ExecutionTime.now();
        observeTraceRecord(
                TraceRecords.succeeded(
                        finishedRun.traceContext,
                        end.timestamp,
                        end.millisSince(finishedRun.started)));
    }

    private void abortActiveRun(Object key, @Nullable ActiveRun run, Throwable failure) {
        if (run == null || !activeRuns.remove(key, run)) {
            return;
        }
        ExecutionTime end = ExecutionTime.now();
        observeTraceRecord(
                TraceRecords.failed(
                        run.traceContext,
                        end.timestamp,
                        end.millisSince(run.started),
                        failure,
                        null));
    }

    /** An active agent run and its scheduling order for continuation-based execution. */
    private static final class ActiveRun {
        /** Root Event identity used to track runs triggered by the pending watermark. */
        private final String eventId;

        /** Processing-start order of the input that started this run. */
        private final long recordIndex;

        /** Next Action index used to order asynchronous work within this run. */
        private long nextTaskIndex;

        private final TraceContext traceContext;

        private final ExecutionTime started;

        private ActiveRun(
                long recordIndex,
                String eventId,
                TraceContext traceContext,
                ExecutionTime started) {
            this.recordIndex = recordIndex;
            this.eventId = eventId;
            this.traceContext = traceContext;
            this.started = started;
        }
    }
}
