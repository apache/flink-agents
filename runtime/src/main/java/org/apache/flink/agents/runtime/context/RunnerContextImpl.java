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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.configuration.DurationUtils;
import org.apache.flink.agents.api.configuration.ReadableConfiguration;
import org.apache.flink.agents.api.context.AsyncFuture;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.context.DurableFuture;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.MemoryUpdate;
import org.apache.flink.agents.api.context.Outcome;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.context.TimerMode;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.memory.BaseLongTermMemory;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.subagent.SubagentFuture;
import org.apache.flink.agents.api.subagent.SubagentSetup;
import org.apache.flink.agents.api.trace.ExecutionReporter;
import org.apache.flink.agents.api.trace.TraceContext;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.apache.flink.agents.api.trace.TraceRecords;
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.plan.utils.CancellationUtils;
import org.apache.flink.agents.plan.utils.JsonUtils;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.CallResult;
import org.apache.flink.agents.runtime.chat.ChatSubgraphDefinition;
import org.apache.flink.agents.runtime.lifecycle.ComponentExecutionListener;
import org.apache.flink.agents.runtime.memory.CachedMemoryStore;
import org.apache.flink.agents.runtime.memory.EventAttachmentUtils;
import org.apache.flink.agents.runtime.memory.InteranlBaseLongTermMemory;
import org.apache.flink.agents.runtime.memory.MemoryEventBuilder;
import org.apache.flink.agents.runtime.memory.MemoryEventSettings;
import org.apache.flink.agents.runtime.memory.MemoryObjectImpl;
import org.apache.flink.agents.runtime.memory.MemoryValueObservation;
import org.apache.flink.agents.runtime.metrics.BuiltInMetrics;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.subagent.InternalSubagentSetup;
import org.apache.flink.agents.runtime.subgraph.SubgraphCallManager;
import org.apache.flink.agents.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agents.runtime.subgraph.SubgraphFuture;
import org.apache.flink.agents.runtime.subgraph.SubgraphInvocation;
import org.apache.flink.agents.runtime.timer.TimerOperation;
import org.apache.flink.agents.runtime.trace.ExecutionTime;
import org.apache.flink.agents.runtime.utils.DeterministicIdAllocator;
import org.apache.flink.agents.runtime.utils.EventUtil;
import org.apache.flink.agents.runtime.utils.IdAllocatorSource;
import org.apache.flink.agents.runtime.utils.RuntimeIdentity;
import org.apache.flink.annotation.Internal;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.streaming.api.TimeDomain;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.InstantiationUtil;
import org.apache.flink.util.Preconditions;
import org.apache.flink.util.function.ThrowingRunnable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The implementation class of {@link RunnerContext}, which serves as the execution context for
 * actions.
 */
public class RunnerContextImpl implements RunnerContext, ExecutionReporter {

    protected static final ObjectMapper OBJECT_MAPPER = JacksonMapperFactory.builder().build();

    public static class MemoryContext {
        private final CachedMemoryStore sensoryMemStore;
        private final CachedMemoryStore shortTermMemStore;
        private final List<MemoryUpdate> sensoryMemoryUpdates;
        private final List<MemoryUpdate> shortTermMemoryUpdates;
        private final List<MemoryValueObservation> sensoryMemoryReads;
        private final List<MemoryValueObservation> shortTermMemoryReads;

        public MemoryContext(
                CachedMemoryStore sensoryMemStore, CachedMemoryStore shortTermMemStore) {
            this.sensoryMemStore = sensoryMemStore;
            this.shortTermMemStore = shortTermMemStore;
            this.sensoryMemoryUpdates = new LinkedList<>();
            this.shortTermMemoryUpdates = new LinkedList<>();
            this.sensoryMemoryReads = new LinkedList<>();
            this.shortTermMemoryReads = new LinkedList<>();
        }

        public List<MemoryUpdate> getShortTermMemoryUpdates() {
            return shortTermMemoryUpdates;
        }

        public List<MemoryUpdate> getSensoryMemoryUpdates() {
            return sensoryMemoryUpdates;
        }

        public List<MemoryValueObservation> getSensoryMemoryReads() {
            return sensoryMemoryReads;
        }

        public List<MemoryValueObservation> getShortTermMemoryReads() {
            return shortTermMemoryReads;
        }

        private void clearReadObservations() {
            sensoryMemoryReads.clear();
            shortTermMemoryReads.clear();
        }

        public CachedMemoryStore getShortTermMemStore() {
            return shortTermMemStore;
        }

        public CachedMemoryStore getSensoryMemStore() {
            return sensoryMemStore;
        }
    }

    /**
     * Call reporting context for one Action execution. The runtime retains it when the Action
     * resumes through a continuation task and rebinds it when switching the shared runner context.
     */
    @Internal
    public static final class ExecutionReportingContext {
        private final TraceContext actionTraceContext;
        private final List<ComponentExecutionListener> listeners;
        // This context follows the Action across yields and is discarded with it at termination.
        private final Map<String, ExecutionTime> starts = new HashMap<>();

        public ExecutionReportingContext(
                TraceContext actionTraceContext, List<ComponentExecutionListener> listeners) {
            this.actionTraceContext = actionTraceContext;
            this.listeners = List.copyOf(listeners);
        }

        private TraceRecord createRecord(
                String executionId,
                String entityType,
                String entityName,
                Map<String, Object> entityMetadata,
                ExecutionTime time,
                String status,
                @Nullable String problemCategory,
                Map<String, Object> attributes) {
            boolean terminal =
                    TraceRecord.Statuses.SUCCESS.equals(status)
                            || TraceRecord.Statuses.FAILED.equals(status);
            TraceRecord record =
                    new TraceRecord(
                            actionTraceContext.childExecution(
                                    executionId, entityType, entityName, entityMetadata),
                            time.timestamp,
                            status,
                            problemCategory,
                            terminal ? time.millisSince(starts.get(executionId)) : null,
                            attributes);
            if (TraceRecord.Statuses.STARTED.equals(status)) {
                starts.putIfAbsent(executionId, time);
            } else if (terminal) {
                starts.remove(executionId);
            }
            return record;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(RunnerContextImpl.class);

    protected List<Event> pendingEvents = new ArrayList<>();
    private List<TimerOperation> timerOperations = new ArrayList<>();
    private final TypeSerializer<Event> eventSerializer;

    protected final FlinkAgentsMetricGroupImpl agentMetricGroup;
    protected final Runnable mailboxThreadChecker;
    protected final AgentPlan agentPlan;
    protected final ResourceCache resourceCache;
    protected final BuiltInMetrics builtInMetrics;

    protected MemoryContext memoryContext;
    protected String actionName;
    protected InteranlBaseLongTermMemory ltm;

    /**
     * Resource/configuration environment, or {@code null} for the root plan. A chat inherits its
     * caller's environment; an internal subagent selects its child plan. Event routing is separate.
     */
    @Nullable private ResourceScope resourceScope;

    /**
     * The raw key of the record the current task belongs to; see {@link #switchActionContext} for
     * why it is kept beside {@link #contextKey} rather than derived from it.
     */
    @Nullable private Object recordKey;

    /**
     * The current action's id counters, replaced on each task switch or restore. Owned by {@code
     * ActionTaskContextManager}; this is only the reference the executing action reads through,
     * exactly as for the memory context.
     */
    @Nullable private IdAllocatorSource idAllocatorSource;

    private RuntimeIdentity.OutputIdentityAllocator outputIdentities;

    @Nullable private SubgraphInvocation<?> subgraphInvocation;

    /**
     * Whether the operator uses Flink's batch state backend, which fires and discards every timer
     * of a key as soon as the input switches to the next key. Timer registration is rejected then.
     */
    private final boolean usesBatchStateBackend;

    private SubgraphCallManager subgraphCalls = new SubgraphCallManager();

    /**
     * Starts a call's graph as soon as it is issued, installed only by an engine whose actions
     * never yield. See {@link #dispatchSubgraphBootstrap()}.
     */
    @Nullable private ThrowingRunnable<Exception> subgraphBootstrapDispatcher;

    /** Textual key shared by long-term-memory isolation and framework observation events. */
    protected String contextKey;

    /** Stable identifier that isolates observations for one logical action execution. */
    protected String observationId;

    /** True when the current action was triggered by a memory event: suppress observation. */
    protected boolean observationSuppressed;

    /** True when at least one LTM operation records observations for the current action. */
    protected boolean ltmObservationEnabled;

    /** Resolved per-operation memory-event switches; config is fixed per agent plan. */
    private final MemoryEventSettings memoryEventSettings;

    /** Whether the fixed job-level configuration enables any LTM observation. */
    private final boolean ltmObservationConfigured;

    /** Call reporting context of the current Action execution. */
    @Nullable private ExecutionReportingContext executionReportingContext;

    /** Context for fine-grained durable execution, may be null if not enabled. */
    @Nullable protected DurableExecutionContext durableExecutionContext;

    public RunnerContextImpl(
            FlinkAgentsMetricGroupImpl agentMetricGroup,
            Runnable mailboxThreadChecker,
            AgentPlan agentPlan,
            ResourceCache resourceCache,
            String jobIdentifier,
            TypeSerializer<Event> eventSerializer,
            boolean usesBatchStateBackend) {
        this.eventSerializer = eventSerializer;
        this.usesBatchStateBackend = usesBatchStateBackend;
        this.agentMetricGroup = agentMetricGroup;
        this.mailboxThreadChecker = mailboxThreadChecker;
        this.agentPlan = agentPlan;
        this.resourceCache = resourceCache;
        this.builtInMetrics =
                agentMetricGroup == null
                        ? null
                        : new BuiltInMetrics(
                                agentMetricGroup,
                                agentPlan,
                                toolName -> resourceCache.hasResource(toolName, ResourceType.TOOL));
        this.memoryEventSettings = MemoryEventSettings.from(agentPlan.getConfigData());
        this.ltmObservationConfigured =
                memoryEventSettings.generate(MemoryEventSettings.MemoryOp.LONG_TERM_UPDATE)
                        || memoryEventSettings.generate(MemoryEventSettings.MemoryOp.LONG_TERM_GET)
                        || memoryEventSettings.generate(
                                MemoryEventSettings.MemoryOp.LONG_TERM_SEARCH);
    }

    public void setLongTermMemory(InteranlBaseLongTermMemory ltm) {
        this.ltm = ltm;
    }

    /** The metrics in effect: the child plan's while inside a sub-agent call, else the root's. */
    public BuiltInMetrics getBuiltInMetrics() {
        return resourceScope != null ? resourceScope.getBuiltInMetrics() : builtInMetrics;
    }

    /**
     * Selects the task's resource/configuration environment on every context switch. Passing {@code
     * null} restores the root plan; it does not change the event-routing boundary.
     */
    public void setResourceScope(@Nullable ResourceScope resourceScope) {
        this.resourceScope = resourceScope;
    }

    /** The resource environment in effect, or {@code null} for the root plan. */
    @Nullable
    public ResourceScope getResourceScope() {
        return resourceScope;
    }

    /** Installs the operator-wide registry shared by every internal call adapter. */
    public void setSubgraphCalls(SubgraphCallManager calls) {
        this.subgraphCalls = calls;
    }

    public SubgraphCallManager getSubgraphCalls() {
        return subgraphCalls;
    }

    /** Sets the graph whose action is running, not a child call that the action is awaiting. */
    public void setSubgraphInvocation(@Nullable SubgraphInvocation<?> invocation) {
        this.subgraphInvocation = invocation;
    }

    @Nullable
    public SubgraphInvocation<?> getSubgraphInvocation() {
        return subgraphInvocation;
    }

    /**
     * The raw key of the caller's record, for a subgraph invocation to carry into record-scoped
     * cleanup. Null outside an executing action.
     */
    @Nullable
    public Object getRecordKey() {
        return recordKey;
    }

    /** Installs the current task's id counters, or clears them when it carries none. */
    public void setIdAllocatorSource(@Nullable IdAllocatorSource idAllocatorSource) {
        this.idAllocatorSource = idAllocatorSource;
    }

    /** The current action's id counters, read back by a transfer to hand them to its successor. */
    @Nullable
    public IdAllocatorSource getIdAllocatorSource() {
        return idAllocatorSource;
    }

    public void setOutputIdentities(RuntimeIdentity.OutputIdentityAllocator identities) {
        this.outputIdentities = identities;
    }

    public RuntimeIdentity.OutputIdentityAllocator getOutputIdentities() {
        return outputIdentities;
    }

    /** Reserves an occurrence before a graph is started or its completed result is replayed. */
    public String reserveOutputIdentity() {
        return Preconditions.checkNotNull(
                        outputIdentities, "Output identity requires an executing action")
                .nextId();
    }

    public void assignOutputIdentity(Event event) {
        Preconditions.checkNotNull(outputIdentities, "Output identity requires an executing action")
                .assign(event);
    }

    /**
     * The id counter of the executing action for one call target — a named sub-agent, or the
     * built-in chat graph's own namespace.
     */
    public DeterministicIdAllocator idAllocator(String targetName) {
        return Preconditions.checkNotNull(
                        idAllocatorSource, "Id allocation requires an executing action")
                .allocator(targetName);
    }

    /** Reserve a Python chat call without starting its child graph. */
    public String prepareChatCall(String requestJson) throws Exception {
        ChatRequestEvent request = (ChatRequestEvent) Event.fromJson(requestJson);
        return preparePythonSubgraph(
                new SubgraphFuture<>(
                        this,
                        () -> ChatSubgraphDefinition.invocationFor(this),
                        request,
                        result -> result));
    }

    /** Reserve an internal subagent call in the same input order as Python durable calls. */
    public String prepareInternalSubagentCall(
            String scope, String sessionId, String callId, Object prompt) throws Exception {
        Resource resource = getResource(scope, ResourceType.AGENT);
        Preconditions.checkState(
                resource instanceof InternalSubagentSetup,
                "AGENT resource is not an internal subagent setup: " + scope);
        InternalSubagentSetup setup = (InternalSubagentSetup) resource;
        return preparePythonSubgraph(
                new SubgraphFuture<>(
                        this,
                        () -> setup.invocation(this, sessionId, callId),
                        prompt,
                        result -> result));
    }

    private String preparePythonSubgraph(SubgraphFuture<?, ?> future) throws Exception {
        // Python yields its generator to the mailbox on every supported JDK; it does not
        // block an action worker and therefore does not need Java's releasable-operator guard.
        checkMailboxThread();
        future.prepare(this);
        getSubgraphCalls().registerPythonCall(future);
        return future.getInvocation().getId();
    }

    /** Start an already reserved call when the Python gather has available capacity. */
    public void startSubgraphCall(String id) throws Exception {
        checkMailboxThread();
        getSubgraphCalls().getPythonCall(id).start();
    }

    /** A cancelled notification is not a completed call result. */
    public boolean isSubgraphCallReady(String id) {
        checkMailboxThread();
        SubgraphFuture<?, ?> future = getSubgraphCalls().getPythonCall(id);
        CompletableFuture<?> completion = future.getInvocation().completionFuture();
        return future.isDone() || (completion.isDone() && !completion.isCancelled());
    }

    /** Collect and persist the raw result; decoding/mapping remains on the Python side. */
    public String finishSubgraphCall(String id) throws Exception {
        checkMailboxThread();
        Outcome<?> outcome = getSubgraphCalls().getPythonCall(id).finish(null);
        if (outcome.isFailure()) {
            throw outcome.getError();
        }
        return OBJECT_MAPPER.writeValueAsString(outcome.getValue());
    }

    public void cancelSubgraphCall(String id) {
        checkMailboxThread();
        getSubgraphCalls().getPythonCall(id).cancel();
    }

    public void closeSubgraphCall(String id) {
        checkMailboxThread();
        getSubgraphCalls().closePythonCall(id);
    }

    /** Checks thread confinement for runtime components accessing this shared context. */
    public void checkMailboxThread() {
        mailboxThreadChecker.run();
    }

    /**
     * Points this shared context at one action execution.
     *
     * <p>The record's key arrives in both forms because they are not interconvertible here: {@code
     * recordKey} is the operator's raw Flink key, which a subgraph invocation carries so that
     * record-scoped cleanup can match it with {@code Objects.equals}, while {@code contextKey} is
     * the resolved string form whose derivation depends on the input language and on whether a
     * Python key arrived pickled.
     */
    public void switchActionContext(
            String actionName,
            MemoryContext memoryContext,
            List<Event> pendingEvents,
            @Nullable Object recordKey,
            String contextKey,
            @Nullable String observationId,
            boolean observationSuppressed,
            @Nullable ExecutionReportingContext executionReportingContext) {
        this.actionName = actionName;
        this.memoryContext = memoryContext;
        this.pendingEvents = pendingEvents;
        this.recordKey = recordKey;
        this.contextKey = contextKey;
        this.observationId = observationId;
        this.observationSuppressed = observationSuppressed;
        this.ltmObservationEnabled = !observationSuppressed && ltmObservationConfigured;
        this.executionReportingContext = executionReportingContext;
        this.subgraphBootstrapDispatcher = null;
        if (ltm != null) {
            ltm.switchContext(contextKey, observationId, observationSuppressed);
        }
    }

    /** Direct Java chat calls require the Java-specific runner context. */
    @Override
    public DurableFuture<ChatResult> chat(ChatRequestEvent request) {
        throw new UnsupportedOperationException("Chat calls require an event-backed runtime");
    }

    @Override
    public SubagentFuture submitSubagent(
            SubagentSetup setup, Object prompt, @Nullable String sessionId, @Nullable String callId)
            throws Exception {
        mailboxThreadChecker.run();
        return currentResourceCache()
                .getSubagentExecutor(setup)
                .submit(this, prompt, sessionId, callId);
    }

    public MemoryContext getMemoryContext() {
        return memoryContext;
    }

    @Override
    public FlinkAgentsMetricGroupImpl getAgentMetricGroup() {
        return agentMetricGroup;
    }

    @Override
    public FlinkAgentsMetricGroupImpl getActionMetricGroup() {
        return agentMetricGroup.getSubGroup("action", actionName);
    }

    @Override
    public void sendEvent(Event event) {
        mailboxThreadChecker.run();
        Preconditions.checkArgument(
                !EventUtil.isInputEvent(event),
                "Action '%s' cannot send an InputEvent. The framework creates an InputEvent for "
                        + "each input record. To trigger another Action in the current run, send a "
                        + "custom Event instead, for example new Event(\"retry\").",
                actionName);
        if (subgraphInvocation != null && !(event instanceof SubgraphEvent)) {
            try {
                EventAttachmentUtils.storeEventAttachments(event, this);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to store subgraph event attachments", e);
            }
            event = new SubgraphEvent(subgraphInvocation.getId(), event, false);
        }
        addPendingEvent(event);
    }

    @Override
    public void registerTimer(String timerId, Duration delay, Event event, TimerMode mode) {
        checkTimerRegistration(timerId);
        checkTimerEvent(event, mode);
        Preconditions.checkNotNull(delay, "delay");
        Preconditions.checkArgument(!delay.isNegative(), "Timer delay must be non-negative");
        long millis = Math.addExact(delay.toMillis(), delay.getNano() % 1_000_000 == 0 ? 0 : 1);
        timerOperations.add(
                new TimerOperation(timerId, millis, true, snapshotTimerEvent(event, mode), mode));
    }

    @Override
    public void registerTimerAt(String timerId, Instant deadline, Event event, TimerMode mode) {
        checkTimerRegistration(timerId);
        checkTimerEvent(event, mode);
        Preconditions.checkNotNull(deadline, "deadline");
        long millis =
                Math.addExact(deadline.toEpochMilli(), deadline.getNano() % 1_000_000 == 0 ? 0 : 1);
        timerOperations.add(
                new TimerOperation(timerId, millis, false, snapshotTimerEvent(event, mode), mode));
    }

    @Override
    public void registerEventTimeTimer(String timerId, Instant timestamp, Event event) {
        checkTimerRegistration(timerId);
        checkTimerEvent(event, TimerMode.TRIGGER_AFTER_CURRENT_RUN);
        Preconditions.checkNotNull(timestamp, "timestamp");
        long millis =
                Math.addExact(
                        timestamp.toEpochMilli(), timestamp.getNano() % 1_000_000 == 0 ? 0 : 1);
        timerOperations.add(
                new TimerOperation(
                        timerId,
                        millis,
                        false,
                        TimerOperation.snapshot(event, eventSerializer),
                        TimerMode.TRIGGER_AFTER_CURRENT_RUN,
                        TimeDomain.EVENT_TIME));
    }

    @Override
    public void cancelTimer(String timerId) {
        checkTimerAccess(timerId);
        timerOperations.add(new TimerOperation(timerId, 0, false, null, null));
    }

    private void checkTimerAccess(String timerId) {
        mailboxThreadChecker.run();
        Preconditions.checkArgument(
                timerId != null && !timerId.isBlank(), "Timer ID must not be blank");
        Preconditions.checkState(
                subgraphInvocation == null,
                "Timers cannot outlive an internal subagent or chat invocation");
    }

    private void checkTimerRegistration(String timerId) {
        checkTimerAccess(timerId);
        Preconditions.checkState(
                !usesBatchStateBackend,
                "Timers are not supported in BATCH execution mode with the batch state backend "
                        + "(execution.batch-state-backend.enabled). Run the job in STREAMING "
                        + "execution mode to use timers.");
    }

    private static void checkTimerEvent(Event event, TimerMode mode) {
        Preconditions.checkNotNull(mode, "Timer mode must not be null");
        Preconditions.checkNotNull(event, "event");
        if (mode == TimerMode.TRIGGER_AFTER_CURRENT_RUN) {
            Preconditions.checkArgument(
                    event.getAttachments().isEmpty(),
                    "Timer Events that start a new run cannot carry attachments");
        }
        Preconditions.checkArgument(
                !OutputEvent.EVENT_TYPE.equals(event.getType()),
                "A timer must target an Event handled by an Action");
    }

    private byte[] snapshotTimerEvent(Event event, TimerMode mode) {
        if (mode == TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER) {
            try {
                EventAttachmentUtils.storeEventAttachments(event, this);
            } catch (Exception e) {
                throw new IllegalArgumentException("Failed to store timer Event attachments", e);
            }
        }
        return TimerOperation.snapshot(event, eventSerializer);
    }

    public List<TimerOperation> getTimerOperations() {
        return timerOperations;
    }

    public void setTimerOperations(List<TimerOperation> timerOperations) {
        this.timerOperations = timerOperations;
    }

    /** Resolves relative delays once, at the Action completion commit boundary. */
    public void resolveTimerOperations(
            long now, TraceContext ownerContext, Long timestamp, String producerId)
            throws Exception {
        for (int i = 0; i < timerOperations.size(); i++) {
            timerOperations.set(
                    i, timerOperations.get(i).resolve(now, ownerContext, timestamp, producerId, i));
        }
    }

    /** Enqueues a runtime event without applying user-event or sub-agent routing. */
    public void addPendingEvent(Event event) {
        assignOutputIdentity(event);
        bufferPendingEvent(event);
    }

    /** Enqueues a graph bootstrap using the occurrence reserved during call preparation. */
    public void addSubgraphBootstrap(SubgraphEvent event, String occurrenceId) {
        Preconditions.checkArgument(event.isBootstrap(), "Expected a subgraph bootstrap");
        Preconditions.checkArgument(
                event.getOccurrenceId() == null, "Each send requires a new Event instance");
        event.setOccurrenceId(Preconditions.checkNotNull(occurrenceId));
        bufferPendingEvent(event);
    }

    private void bufferPendingEvent(Event event) {
        try {
            EventAttachmentUtils.storeEventAttachments(event, this);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to store event attachments.", e);
        }
        try {
            JsonUtils.checkSerializable(event);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                    "Event is not JSON serializable. All events sent to context must be JSON serializable.",
                    e);
        }
        pendingEvents.add(event);
    }

    /**
     * Starts the graph of a call issued from this action, if the running engine needs that done
     * before the action finishes. An engine that suspends actions leaves this a no-op, because the
     * operator drains the bootstrap when it drains the caller's yield; an engine that runs an
     * action to completion in one turn installs a dispatcher instead.
     */
    public void dispatchSubgraphBootstrap() throws Exception {
        if (subgraphBootstrapDispatcher != null) {
            subgraphBootstrapDispatcher.run();
        }
    }

    /**
     * Installs the dispatcher {@link #dispatchSubgraphBootstrap()} runs. Cleared on every action
     * context switch, so a binding never leaks from one task to the next on this shared context.
     */
    public void setSubgraphBootstrapDispatcher(
            @Nullable ThrowingRunnable<Exception> subgraphBootstrapDispatcher) {
        this.subgraphBootstrapDispatcher = subgraphBootstrapDispatcher;
    }

    public List<Event> drainEventsAtActionYield(Long timestamp) {
        mailboxThreadChecker.run();
        List<Event> events = new ArrayList<>();
        Iterator<Event> iterator = pendingEvents.iterator();
        while (iterator.hasNext()) {
            Event event = iterator.next();
            if (!(event instanceof SubgraphEvent) || !((SubgraphEvent) event).isBootstrap()) {
                continue;
            }
            // Only call bootstraps must run before completion to unblock the awaiting action.
            if (timestamp != null) {
                event.setSourceTimestamp(timestamp);
            }
            events.add(event);
            iterator.remove();
        }
        return events;
    }

    /** Converts this action's memory records into events and drains all action output events. */
    public List<Event> drainEventsAtActionFinish(Long timestamp) {
        mailboxThreadChecker.run();
        flushMemoryObservation();
        return drainPendingEvents(timestamp);
    }

    public void discardPendingEvents() {
        mailboxThreadChecker.run();
        pendingEvents.clear();
    }

    /**
     * Discards pending LTM observation records for the current key without rolling back written
     * data.
     */
    public void discardMemoryObservation() {
        mailboxThreadChecker.run();
        if (memoryContext != null) {
            memoryContext.clearReadObservations();
        }
        if (ltm == null || !ltmObservationEnabled) {
            return;
        }
        ltm.drainObservationRecordsJson(contextKey, observationId);
    }

    private List<Event> drainPendingEvents(Long timestamp) {
        // Observation events are created at completion, after user emissions.
        for (Event event : pendingEvents) {
            if (event.getOccurrenceId() == null) {
                assignOutputIdentity(event);
            }
        }
        List<Event> list = new ArrayList<>(this.pendingEvents);
        if (timestamp != null) {
            list.forEach(event -> event.setSourceTimestamp(timestamp));
        }
        this.pendingEvents.clear();
        return list;
    }

    private void flushMemoryObservation() {
        if (memoryContext == null) {
            return;
        }
        List<MemoryValueObservation> sensoryReads =
                new ArrayList<>(memoryContext.getSensoryMemoryReads());
        List<MemoryValueObservation> shortTermReads =
                new ArrayList<>(memoryContext.getShortTermMemoryReads());
        memoryContext.clearReadObservations();
        if (observationSuppressed || !memoryEventSettings.anyEnabled()) {
            return;
        }
        List<Map<String, Object>> ltmRecords = Collections.emptyList();
        if (ltm != null && ltmObservationEnabled) {
            try {
                ltmRecords =
                        MemoryEventBuilder.parseLtmObservationRecords(
                                ltm.drainObservationRecordsJson(contextKey, observationId));
            } catch (Exception | LinkageError e) {
                LOG.warn(
                        "LTM observation drain failed for action '{}' and partition key '{}' ({}); skipping records",
                        actionName,
                        contextKey,
                        e.getClass().getSimpleName());
            }
        }
        try {
            pendingEvents.addAll(
                    MemoryEventBuilder.buildWriteEvents(
                            contextKey,
                            memoryContext.getSensoryMemoryUpdates(),
                            memoryContext.getShortTermMemoryUpdates(),
                            memoryEventSettings));
            pendingEvents.addAll(
                    MemoryEventBuilder.buildReadEvents(
                            contextKey, sensoryReads, shortTermReads, memoryEventSettings));
            pendingEvents.addAll(
                    MemoryEventBuilder.buildLtmEvents(contextKey, ltmRecords, memoryEventSettings));
        } catch (RuntimeException | LinkageError e) {
            LOG.warn(
                    "Skipping framework memory observation for action '{}' ({})",
                    actionName,
                    e.getClass().getSimpleName());
        }
    }

    public void checkNoPendingEvents() {
        Preconditions.checkState(
                this.pendingEvents.isEmpty(), "There are pending events remaining in the context.");
    }

    public List<Event> getPendingEvents() {
        return this.pendingEvents;
    }

    @Nullable
    public ExecutionReportingContext getExecutionReportingContext() {
        return this.executionReportingContext;
    }

    public List<MemoryUpdate> getSensoryMemoryUpdates() {
        mailboxThreadChecker.run();
        return List.copyOf(memoryContext.getSensoryMemoryUpdates());
    }

    /**
     * Gets all the updates made to this MemoryObject since it was created or the last time this
     * method was called. This method lives here because it is internally used by the ActionTask to
     * persist memory updates after an action is executed.
     *
     * @return list of memory updates
     */
    public List<MemoryUpdate> getShortTermMemoryUpdates() {
        mailboxThreadChecker.run();
        return List.copyOf(memoryContext.getShortTermMemoryUpdates());
    }

    @Override
    public void reportExecutionCreated(
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                entityMetadata,
                ExecutionTime.now(),
                TraceRecord.Statuses.CREATED,
                null,
                Map.of());
    }

    @Override
    public void reportExecutionStarted(
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                entityMetadata,
                ExecutionTime.now(),
                TraceRecord.Statuses.STARTED,
                null,
                Map.of());
    }

    @Override
    public void reportExecutionStartedAt(
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            String timestamp)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                entityMetadata,
                ExecutionTime.at(timestamp),
                TraceRecord.Statuses.STARTED,
                null,
                Map.of());
    }

    @Override
    public void reportExecutionSucceeded(
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                entityMetadata,
                ExecutionTime.now(),
                TraceRecord.Statuses.SUCCESS,
                null,
                Map.of());
    }

    @Override
    public void reportExecutionSucceededAt(
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            String timestamp)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                entityMetadata,
                ExecutionTime.at(timestamp),
                TraceRecord.Statuses.SUCCESS,
                null,
                Map.of());
    }

    @Override
    public void reportExecutionFailed(
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            Throwable error,
            @Nullable String problemCategory)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                entityMetadata,
                ExecutionTime.now(),
                TraceRecord.Statuses.FAILED,
                problemCategory,
                TraceRecords.errorAttributes(error));
    }

    @Override
    public void reportExecutionFailedAt(
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            Throwable error,
            @Nullable String problemCategory,
            String timestamp)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                entityMetadata,
                ExecutionTime.at(timestamp),
                TraceRecord.Statuses.FAILED,
                problemCategory,
                TraceRecords.errorAttributes(error));
    }

    /**
     * Reports a call under the current Action's context. Record construction and listener delivery
     * are best-effort and do not fail the caller.
     */
    protected void reportChildExecution(
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            ExecutionTime time,
            String status,
            @Nullable String problemCategory,
            Map<String, Object> attributes) {
        mailboxThreadChecker.run();
        ExecutionReportingContext reportingContext = executionReportingContext;
        if (reportingContext == null) {
            return;
        }
        TraceRecord record;
        try {
            record =
                    reportingContext.createRecord(
                            executionId,
                            entityType,
                            entityName,
                            entityMetadata,
                            time,
                            status,
                            problemCategory,
                            attributes);
        } catch (Exception | LinkageError error) {
            LOG.warn(
                    "TraceRecord construction failed for call {}:{} ({}); report was ignored.",
                    entityType,
                    entityName,
                    error.getClass().getSimpleName());
            return;
        }
        for (ComponentExecutionListener listener : reportingContext.listeners) {
            try {
                listener.onExecutionReported(record);
            } catch (Exception | LinkageError error) {
                LOG.warn(
                        "Component execution listener {} failed on a report for action '{}' ({})",
                        listener.getClass().getSimpleName(),
                        reportingContext.actionTraceContext.getEntityName(),
                        error.getClass().getSimpleName());
            }
        }
    }

    @Override
    public MemoryObject getSensoryMemory() throws Exception {
        mailboxThreadChecker.run();
        List<MemoryValueObservation> memoryReads = null;
        if (!observationSuppressed
                && memoryEventSettings.generate(MemoryEventSettings.MemoryOp.SENSORY_READ)) {
            memoryReads = memoryContext.getSensoryMemoryReads();
        }
        return new MemoryObjectImpl(
                MemoryObject.MemoryType.SENSORY,
                memoryContext.getSensoryMemStore(),
                MemoryObjectImpl.ROOT_KEY,
                mailboxThreadChecker,
                memoryContext.getSensoryMemoryUpdates(),
                memoryReads);
    }

    @Override
    public MemoryObject getShortTermMemory() throws Exception {
        mailboxThreadChecker.run();
        List<MemoryValueObservation> memoryReads = null;
        if (!observationSuppressed
                && memoryEventSettings.generate(MemoryEventSettings.MemoryOp.SHORT_TERM_READ)) {
            memoryReads = memoryContext.getShortTermMemoryReads();
        }
        return new MemoryObjectImpl(
                MemoryObject.MemoryType.SHORT_TERM,
                memoryContext.getShortTermMemStore(),
                MemoryObjectImpl.ROOT_KEY,
                mailboxThreadChecker,
                memoryContext.getShortTermMemoryUpdates(),
                memoryReads);
    }

    @Override
    public BaseLongTermMemory getLongTermMemory() throws Exception {
        Preconditions.checkNotNull(this.ltm);
        return this.ltm;
    }

    @Override
    public Resource getResource(String name, ResourceType type) throws Exception {
        mailboxThreadChecker.run();
        ResourceCache cache = currentResourceCache();
        if (cache == null) {
            throw new IllegalStateException("ResourceCache is not available in this context");
        }
        Resource resource = cache.getResource(name, type);
        // Set current action's metric group to the resource
        resource.setMetricGroup(getActionMetricGroup());
        return resource;
    }

    @Override
    public boolean hasResource(String name, ResourceType type) {
        ResourceCache cache = currentResourceCache();
        return cache != null && cache.hasResource(name, type);
    }

    /** The plan in effect: the child plan while inside a sub-agent call, else the root plan. */
    public AgentPlan currentPlan() {
        return resourceScope != null ? resourceScope.getChildPlan() : agentPlan;
    }

    /** The resource cache in effect: the child cache while inside a sub-agent call, else root. */
    public ResourceCache currentResourceCache() {
        return resourceScope != null ? resourceScope.getChildResourceCache() : resourceCache;
    }

    /**
     * Unique name of the sub-agent resource scope in effect while inside a sub-agent call, or
     * {@code null} for a top-level action. Cross-language (Python) entry point invoked over pemja:
     * the Python side resolves resources and action config from the scope initialized when the
     * child cache was created.
     */
    @Nullable
    public String getActiveScopeName() {
        if (resourceScope == null) {
            return null;
        }
        return resourceScope.getScopeName();
    }

    @Override
    public ReadableConfiguration getConfig() {
        return currentPlan().getConfig();
    }

    @Override
    public Map<String, Object> getActionConfig() {
        return currentPlan().getActionConfig(actionName);
    }

    @Override
    public Object getActionConfigValue(String key) {
        return currentPlan().getActionConfigValue(actionName, key);
    }

    @Override
    public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
        if (durableExecutionContext != null) {
            Callable<T> reconcileCallable = callable.reconciler();
            if (reconcileCallable != null) {
                return durableExecuteSyncWithReconcile(callable, reconcileCallable);
            }
        }
        return durableExecuteCompletionOnly(callable, callable::call);
    }

    @Override
    public <T> AsyncFuture<T> executeAsync(Callable<T> callable) {
        return new SingleAsyncFuture<>(this, Preconditions.checkNotNull(callable));
    }

    /**
     * Runs one blocking call through this engine's async mechanism and returns its result. Public
     * because {@code SubgraphExecution} offloads a graph-call wait through it on an engine that has
     * no continuation to yield.
     */
    public <T> T resolveAsync(Callable<T> callable) throws Exception {
        return callable.call();
    }

    @Override
    public <T> DurableFuture<T> durableExecuteAsync(DurableCallable<T> callable) {
        Preconditions.checkNotNull(callable);
        return durableExecuteAsync(callable.getId(), callable.getResultClass(), () -> callable);
    }

    /**
     * Reserves a durable call before invoking user preparation on the mailbox. Terminal replay
     * skips preparation; ordinary preparation failures are recorded in the same slot as execution.
     * The prepared callable must use the supplied id and result class.
     */
    public <T> DurableFuture<T> durableExecuteAsync(
            String id, Class<T> resultClass, Callable<DurableCallable<T>> preparation) {
        return new SingleDurableFuture<>(
                this,
                Preconditions.checkNotNull(id),
                Preconditions.checkNotNull(resultClass),
                Preconditions.checkNotNull(preparation));
    }

    @Override
    public <T> AsyncFuture<List<Outcome<T>>> gather(List<? extends AsyncFuture<T>> futures) {
        return new GatherAsyncFuture<>(this, futures);
    }

    /** Launches work without waiting. Java contexts use their managed worker pool. */
    public <T> CompletableFuture<T> submitAsync(Callable<T> callable) {
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            result.complete(callable.call());
        } catch (Throwable e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    public void awaitCompletion(CompletableFuture<?> future) throws Exception {
        try {
            future.get();
        } catch (ExecutionException e) {
            AsyncFutureImpl.rethrowFatal(e.getCause());
            throw (Exception) e.getCause();
        }
    }

    /** Resolves one call through the shared lifecycle, without applying batch timeout settings. */
    public <T> T resolveAsyncFuture(SchedulableFuture<T> future) throws Exception {
        Outcome<T> result = resolveAsyncCalls(List.of(future), 1, null).get(0);
        if (result.isFailure()) {
            throw result.getError();
        }
        return result.getValue();
    }

    /** Resolves a batch using the configured concurrency and timeout. */
    protected <T> List<Outcome<T>> resolveAsyncBatch(List<SchedulableFuture<T>> futures)
            throws Exception {
        int parallelism =
                Math.max(1, getConfig().get(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM));
        Duration timeout = getConfig().get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT);
        return resolveAsyncCalls(futures, parallelism, timeout);
    }

    /** Common lifecycle scheduler for both individual calls and batches. */
    private <T> List<Outcome<T>> resolveAsyncCalls(
            List<SchedulableFuture<T>> futures, int parallelism, @Nullable Duration timeoutDuration)
            throws Exception {
        long timeoutNanos = DurationUtils.positiveNanos(timeoutDuration);
        long deadline = timeoutNanos == 0L ? Long.MAX_VALUE : System.nanoTime() + timeoutNanos;
        Map<SchedulableFuture<T>, CompletableFuture<?>> running = new LinkedHashMap<>();
        Map<SchedulableFuture<T>, Outcome<T>> completed = new IdentityHashMap<>();
        Throwable failure = null;
        try {
            for (SchedulableFuture<T> future : futures) {
                future.validate(this);
            }
            List<SchedulableFuture<T>> pending = new ArrayList<>();
            for (SchedulableFuture<T> future : futures) {
                Outcome<T> saved = future.prepare(this);
                if (saved == null) {
                    pending.add(future);
                } else {
                    completed.put(future, saved);
                }
            }
            int next = 0;
            while (next < pending.size() || !running.isEmpty()) {
                // Preserve completions already available when the action resumes at the deadline.
                for (var iterator = running.entrySet().iterator(); iterator.hasNext(); ) {
                    var entry = iterator.next();
                    if (entry.getValue().isDone()) {
                        completed.put(entry.getKey(), entry.getKey().finish(null));
                        iterator.remove();
                    }
                }
                if (System.nanoTime() >= deadline) {
                    TimeoutException timeout =
                            new TimeoutException(
                                    "Async batch execution timed out after " + timeoutDuration);
                    // Fence all queued suppliers before any cancellation can free a worker.
                    for (SchedulableFuture<T> future : futures) {
                        if (!completed.containsKey(future)) {
                            future.preventStart();
                        }
                    }
                    for (SchedulableFuture<T> future : futures) {
                        if (!completed.containsKey(future)) {
                            future.cancel();
                        }
                    }
                    for (SchedulableFuture<T> future : futures) {
                        if (!completed.containsKey(future)) {
                            // Completion may win the race with cancellation after the sweep.
                            // A cancelled signal is also done, but has no result to preserve.
                            CompletableFuture<?> signal = running.get(future);
                            boolean finished =
                                    signal != null && signal.isDone() && !signal.isCancelled();
                            completed.put(future, future.finish(finished ? null : timeout));
                        }
                    }
                    break;
                }
                while (next < pending.size() && running.size() < parallelism) {
                    SchedulableFuture<T> future = pending.get(next++);
                    CompletableFuture<?> signal = future.start();
                    if (signal.isDone()) {
                        // Completed/replayed calls neither use workers nor occupy batch capacity.
                        completed.put(future, future.finish(null));
                    } else {
                        running.put(future, signal);
                    }
                }
                if (!running.isEmpty()) {
                    CompletableFuture<Object> progress =
                            CompletableFuture.anyOf(
                                    running.values().toArray(new CompletableFuture<?>[0]));
                    CompletableFuture<Void> signal = progress.handle((value, error) -> null);
                    if (deadline != Long.MAX_VALUE) {
                        signal.orTimeout(
                                Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    }
                    try {
                        awaitCompletion(signal);
                    } catch (TimeoutException ignored) {
                        /* handled above */
                    } catch (Exception e) {
                        // Call failures are collected by finish(); this signal only reports
                        // progress, so other wait failures belong to the runtime protocol.
                        AsyncFutureImpl.rethrowFatal(e);
                        throw UncapturableException.wrap(e);
                    }
                }
            }
            List<Outcome<T>> outcomes = new ArrayList<>();
            for (SchedulableFuture<T> future : futures) {
                outcomes.add(completed.get(future));
            }
            return outcomes;
        } catch (Exception | Error e) {
            failure = e;
            for (SchedulableFuture<T> future : futures) {
                if (!completed.containsKey(future)) {
                    try {
                        future.preventStart();
                    } catch (RuntimeException | Error stop) {
                        ExceptionUtils.firstOrSuppressed(stop, e);
                    }
                }
            }
            for (SchedulableFuture<T> future : futures) {
                if (!completed.containsKey(future)) {
                    try {
                        future.cancel();
                    } catch (RuntimeException | Error abort) {
                        ExceptionUtils.firstOrSuppressed(abort, e);
                    }
                }
            }
            throw e;
        } finally {
            Throwable cleanupFailure = failure;
            for (SchedulableFuture<T> future : futures) {
                try {
                    future.close();
                } catch (RuntimeException | Error e) {
                    cleanupFailure = ExceptionUtils.firstOrSuppressed(e, cleanupFailure);
                }
            }
            if (failure == null && cleanupFailure != null) {
                ExceptionUtils.rethrow(cleanupFailure);
            }
        }
    }

    /**
     * Executes a durable call using the completion-only state machine.
     *
     * @param durableCallable durable call that provides the durable execution identity and result
     *     metadata
     * @param executionCallable concrete execution boundary for the current path, such as direct
     *     sync execution or Java-specific async execution
     */
    protected <T> T durableExecuteCompletionOnly(
            DurableCallable<T> durableCallable, Callable<T> executionCallable) throws Exception {
        String functionId = durableCallable.getId();

        CallResult current = getCurrentCallResult();
        if (current != null && current.matches(functionId) && current.isPending()) {
            return executeAndFinalizeCurrentCall(functionId, executionCallable);
        }

        Optional<Outcome<T>> cachedResult =
                tryGetCachedResult(functionId, durableCallable.getResultClass());
        if (cachedResult.isPresent()) {
            return cachedResult.get().getValue();
        }

        T result = null;
        Exception exception = null;
        try {
            result = executionCallable.call();
        } catch (Exception e) {
            if (CancellationUtils.isCancellation(e)) {
                if (CancellationUtils.isInterruption(e)) {
                    Thread.currentThread().interrupt();
                }
                throw e;
            }
            // A framework fault is not this call's outcome, so it is not recorded as one.
            if (UncapturableException.isUncapturable(e)) {
                throw e;
            }
            exception = e;
        }

        recordDurableCompletion(functionId, result, exception);

        if (exception != null) {
            throw exception;
        }
        return result;
    }

    private <T> T durableExecuteSyncWithReconcile(
            DurableCallable<T> callable, Callable<T> reconcileCallable) throws Exception {
        return durableExecuteWithReconcile(callable, reconcileCallable, callable::call);
    }

    /**
     * Durable record of a failed call.
     *
     * <p>Besides the class name and message, the record carries the exception itself in Java
     * serialized form, so replay rethrows the same type with its fields. When the exception cannot
     * be serialized, or the serialized form cannot be read back (for example after the class
     * changed), replay falls back to rebuilding the exception from its class name and message.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DurableExecutionException {
        private static final String FIELD_MESSAGE = "message";
        private static final String FIELD_EXCEPTION_CLASS = "exceptionClass";
        private static final String FIELD_SERIALIZED_EXCEPTION = "serializedException";

        @JsonProperty(FIELD_EXCEPTION_CLASS)
        private final String exceptionClass;

        @JsonProperty(FIELD_MESSAGE)
        private final String message;

        @JsonProperty(FIELD_SERIALIZED_EXCEPTION)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Nullable
        private final byte[] serializedException;

        public DurableExecutionException() {
            this(null, null, null);
        }

        public DurableExecutionException(String exceptionClass, String message) {
            this(exceptionClass, message, null);
        }

        public DurableExecutionException(
                String exceptionClass, String message, @Nullable byte[] serializedException) {
            this.exceptionClass = exceptionClass;
            this.message = message;
            this.serializedException = serializedException;
        }

        public static DurableExecutionException fromException(Exception e) {
            return new DurableExecutionException(
                    e.getClass().getName(), e.getMessage(), trySerialize(e));
        }

        public Exception toException() {
            ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
            if (classLoader == null) {
                classLoader = RunnerContextImpl.class.getClassLoader();
            }
            if (serializedException != null) {
                try {
                    Object restored =
                            InstantiationUtil.deserializeObject(serializedException, classLoader);
                    if (restored instanceof Exception) {
                        return (Exception) restored;
                    }
                } catch (Exception | LinkageError e) {
                    LOG.warn(
                            "Could not deserialize the recorded {}; rebuilding it from its "
                                    + "class name and message.",
                            exceptionClass,
                            e);
                }
            }
            return fromClassAndMessage(classLoader);
        }

        @Nullable
        private static byte[] trySerialize(Exception e) {
            try {
                return InstantiationUtil.serializeObject(e);
            } catch (Exception | LinkageError ex) {
                LOG.debug(
                        "Could not serialize {}; replay will rebuild it from its class name "
                                + "and message.",
                        e.getClass().getName(),
                        ex);
                return null;
            }
        }

        private Exception fromClassAndMessage(ClassLoader classLoader) {
            if (exceptionClass == null) {
                return new RuntimeException(message);
            }
            try {
                Class<?> clazz = Class.forName(exceptionClass, true, classLoader);
                if (Exception.class.isAssignableFrom(clazz)) {
                    @SuppressWarnings("unchecked")
                    Class<? extends Exception> exceptionClazz = (Class<? extends Exception>) clazz;
                    try {
                        return exceptionClazz.getConstructor(String.class).newInstance(message);
                    } catch (NoSuchMethodException ignored) {
                        return new RuntimeException(exceptionClass + ": " + message);
                    }
                }
            } catch (ReflectiveOperationException ignored) {
                // Fall back to a generic wrapper below.
            }
            return new RuntimeException(exceptionClass + ": " + message);
        }
    }

    @Override
    public void close() throws Exception {
        if (this.ltm != null) {
            this.ltm.close();
            this.ltm = null;
        }
    }

    public String getActionName() {
        return actionName;
    }

    public void persistMemory() throws Exception {
        memoryContext.getSensoryMemStore().persistCache();
        memoryContext.getShortTermMemStore().persistCache();
    }

    public void clearSensoryMemory() throws Exception {
        memoryContext.getSensoryMemStore().clear();
    }

    public void setDurableExecutionContext(
            @Nullable DurableExecutionContext durableExecutionContext) {
        this.durableExecutionContext = durableExecutionContext;
    }

    @Nullable
    public DurableExecutionContext getDurableExecutionContext() {
        return durableExecutionContext;
    }

    public void clearDurableExecutionContext() {
        this.durableExecutionContext = null;
    }

    /**
     * Matches the next call result for recovery, or clears subsequent results if mismatch detected.
     *
     * <p>This method delegates to the {@link DurableExecutionContext} if present.
     *
     * @param functionId the function identifier
     * @return array containing [isHit (boolean), resultPayload (byte[]), exceptionPayload
     *     (byte[])], or null if miss or durable execution is not enabled
     */
    public Object[] matchNextOrClearSubsequentCallResult(String functionId) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            return durableExecutionContext.matchNextOrClearSubsequentCallResult(functionId);
        }
        return null;
    }

    /**
     * Records a completed call and persists the ActionState.
     *
     * <p>This method delegates to the {@link DurableExecutionContext} if present.
     *
     * @param functionId the function identifier
     * @param resultPayload the serialized result (null if exception)
     * @param exceptionPayload the serialized exception (null if success)
     */
    public void recordCallCompletion(
            String functionId, byte[] resultPayload, byte[] exceptionPayload) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            durableExecutionContext.recordCallCompletion(
                    functionId, resultPayload, exceptionPayload);
        }
    }

    /** Appends a pending durable call slot at the current call index. */
    public void appendPendingCall(String functionId) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            durableExecutionContext.appendPendingCall(functionId);
        }
    }

    public void reservePendingBatch(List<String> functionIds) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null && !functionIds.isEmpty()) {
            durableExecutionContext.reservePendingBatch(functionIds);
        }
    }

    /** Finalizes the pending durable call slot at the current call index. */
    public void finalizeCurrentCall(
            String functionId, byte[] resultPayload, byte[] exceptionPayload) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            durableExecutionContext.finalizeCurrentCall(
                    functionId, resultPayload, exceptionPayload);
        }
    }

    public void finalizeCallAt(
            int index, String functionId, byte[] resultPayload, byte[] exceptionPayload) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            durableExecutionContext.finalizeCallAt(
                    index, functionId, resultPayload, exceptionPayload);
        }
    }

    public void advanceCallIndexBy(int count) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            durableExecutionContext.advanceCallIndexBy(count);
        }
    }

    /**
     * Clears persisted call results from the current call index onward and persists immediately.
     */
    public void clearCallResultsFromCurrentIndexAndPersist() {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            durableExecutionContext.clearCallResultsFromCurrentIndexAndPersist();
        }
    }

    public void clearCallResultsFromAndPersist(int index) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            durableExecutionContext.clearCallResultsFromAndPersist(index);
        }
    }

    public int getCurrentCallIndex() {
        mailboxThreadChecker.run();
        if (durableExecutionContext == null) {
            return 0;
        }
        return durableExecutionContext.getCurrentCallIndex();
    }

    /**
     * Returns the current durable call result as an array of fields for bridge consumers, or null
     * if no persisted slot exists at the current call index.
     */
    public Object[] getCurrentCallResultFields() {
        CallResult current = getCurrentCallResult();
        if (current == null) {
            return null;
        }
        return new Object[] {
            current.getFunctionId(),
            current.isPending() ? "PENDING" : current.isFailure() ? "FAILED" : "SUCCEEDED",
            current.getResultPayload(),
            current.getExceptionPayload()
        };
    }

    protected <T> Outcome<T> readTerminalOutcomeAt(
            int index, String functionId, Class<T> resultClass) throws Exception {
        CallResult callResult = getCallResultAt(index);
        if (callResult == null || callResult.isPending()) {
            throw new IllegalStateException(
                    String.format(
                            "Expected a terminal durable call result at index %s for "
                                    + "functionId=%s",
                            index, functionId));
        }
        try {
            if (callResult.getExceptionPayload() != null) {
                DurableExecutionException exception =
                        OBJECT_MAPPER.readValue(
                                callResult.getExceptionPayload(), DurableExecutionException.class);
                return Outcome.failure(exception.toException());
            }
            if (callResult.getResultPayload() == null) {
                return Outcome.success(null);
            }
            return Outcome.success(
                    OBJECT_MAPPER.readValue(callResult.getResultPayload(), resultClass));
        } catch (JsonProcessingException e) {
            return Outcome.failure(e);
        }
    }

    protected CallResult getCurrentCallResult() {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            return durableExecutionContext.getCurrentCallResult();
        }
        return null;
    }

    protected CallResult getCallResultAt(int index) {
        mailboxThreadChecker.run();
        if (durableExecutionContext != null) {
            return durableExecutionContext.getCallResultAt(index);
        }
        return null;
    }

    /**
     * Returns the recorded outcome of the next durable call when it matches and has finished, or an
     * empty {@code Optional} when there is nothing to replay. A recorded failure is rethrown. A
     * recorded success may carry a {@code null} value (for example a {@code Void} call), so the
     * presence of the outcome, not its value, marks the hit.
     */
    public <T> Optional<Outcome<T>> tryGetCachedResult(String functionId, Class<T> resultClass)
            throws Exception {
        Object[] cached = matchNextOrClearSubsequentCallResult(functionId);
        if (cached != null && (Boolean) cached[0]) {
            byte[] resultPayload = (byte[]) cached[1];
            byte[] exceptionPayload = (byte[]) cached[2];

            if (exceptionPayload != null) {
                DurableExecutionException cachedException =
                        OBJECT_MAPPER.readValue(exceptionPayload, DurableExecutionException.class);
                throw cachedException.toException();
            } else if (resultPayload != null) {
                return Optional.of(
                        Outcome.success(OBJECT_MAPPER.readValue(resultPayload, resultClass)));
            } else {
                return Optional.of(Outcome.success(null));
            }
        }
        return Optional.empty();
    }

    /** Serializes and persists a terminal result for runtime-managed durable calls. */
    public void recordDurableCompletion(String functionId, Object result, Exception exception)
            throws Exception {
        byte[] resultPayload = serializeDurableResult(result);
        byte[] exceptionPayload = serializeDurableException(exception);
        recordCallCompletion(functionId, resultPayload, exceptionPayload);
    }

    /**
     * Executes a durable call using the reconcile-enabled state machine.
     *
     * @param durableCallable durable call that provides the durable execution identity and result
     *     metadata
     * @param reconcileCallable reconcile boundary used to recover a terminal outcome from a pending
     *     durable call
     * @param executionCallable concrete execution boundary for the current path when recovery
     *     starts or restarts the original durable call
     */
    protected <T> T durableExecuteWithReconcile(
            DurableCallable<T> durableCallable,
            Callable<T> reconcileCallable,
            Callable<T> executionCallable)
            throws Exception {
        String functionId = durableCallable.getId();
        Preconditions.checkState(
                durableExecutionContext != null, "durableExecutionContext must not be null");

        CallResult current = getCurrentCallResult();

        if (current == null) {
            appendPendingCall(functionId);
            return executeAndFinalizeCurrentCall(functionId, executionCallable);
        }

        if (!current.matches(functionId)) {
            clearCallResultsFromCurrentIndexAndPersist();
            appendPendingCall(functionId);
            return executeAndFinalizeCurrentCall(functionId, executionCallable);
        }

        if (!current.isPending()) {
            Optional<Outcome<T>> cachedResult =
                    tryGetCachedResult(functionId, durableCallable.getResultClass());
            if (cachedResult.isPresent()) {
                return cachedResult.get().getValue();
            }
            throw new IllegalStateException(
                    String.format(
                            "Expected a terminal durable call result at index %s for "
                                    + "functionId=%s",
                            durableExecutionContext.getCurrentCallIndex(), functionId));
        }

        return executeAndFinalizeCurrentCall(functionId, reconcileCallable);
    }

    protected <T> T executeAndFinalizeCurrentCall(String functionId, Callable<T> callSupplier)
            throws Exception {
        T result = null;
        Exception exception = null;
        try {
            result = callSupplier.call();
        } catch (Exception e) {
            if (CancellationUtils.isCancellation(e)) {
                if (CancellationUtils.isInterruption(e)) {
                    Thread.currentThread().interrupt();
                }
                throw e;
            }
            // A framework fault is not this call's outcome, so it is not recorded as one.
            if (UncapturableException.isUncapturable(e)) {
                throw e;
            }
            exception = e;
        }

        finalizeCurrentCall(
                functionId, serializeDurableResult(result), serializeDurableException(exception));

        if (exception != null) {
            throw exception;
        }
        return result;
    }

    protected byte[] serializeDurableResult(Object result) throws Exception {
        if (result == null) {
            return null;
        }
        try {
            return OBJECT_MAPPER.writeValueAsBytes(result);
        } catch (Exception e) {
            // A tool handler must not continue past a gap in the replay journal.
            AsyncFutureImpl.rethrowFatal(e);
            throw UncapturableException.wrap(e);
        }
    }

    protected byte[] serializeDurableException(Exception exception) throws JsonProcessingException {
        if (exception == null) {
            return null;
        }
        return OBJECT_MAPPER.writeValueAsBytes(DurableExecutionException.fromException(exception));
    }

    protected static class DurableExecutionRuntimeException extends RuntimeException {
        DurableExecutionRuntimeException(Throwable cause) {
            super(cause);
        }
    }

    /**
     * Context for fine-grained durable execution within an action.
     *
     * <p>This class encapsulates all state needed for {@code durable_execute}/{@code
     * durable_execute_async} recovery. During normal execution, each call is recorded as a {@link
     * CallResult}. During recovery, these results are used to skip re-execution of already
     * completed calls.
     */
    public static class DurableExecutionContext {
        private final Object key;
        private final long sequenceNumber;
        private final Action action;
        private final Event event;
        private final ActionState actionState;
        private final ActionStatePersister persister;

        /** Current call index within the action, used for matching CallResults during recovery. */
        private int currentCallIndex;

        /** Snapshot of CallResults loaded during recovery. */
        private List<CallResult> recoveryCallResults;

        public DurableExecutionContext(
                Object key,
                long sequenceNumber,
                Action action,
                Event event,
                ActionState actionState,
                ActionStatePersister persister) {
            this.key = key;
            this.sequenceNumber = sequenceNumber;
            this.action = action;
            this.event = event;
            this.actionState = actionState;
            this.persister = persister;
            this.currentCallIndex = 0;
            this.recoveryCallResults =
                    actionState.getCallResults() != null
                            ? new ArrayList<>(actionState.getCallResults())
                            : new ArrayList<>();
        }

        public int getCurrentCallIndex() {
            return currentCallIndex;
        }

        public ActionState getActionState() {
            return actionState;
        }

        /**
         * Returns the call result at the current call index, or null if the current index does not
         * yet have a persisted slot.
         */
        public CallResult getCurrentCallResult() {
            return getCallResultAt(currentCallIndex);
        }

        public CallResult getCallResultAt(int index) {
            if (index < recoveryCallResults.size()) {
                return recoveryCallResults.get(index);
            }
            return null;
        }

        /**
         * Matches the next call result for recovery, or clears subsequent results if mismatch
         * detected.
         *
         * @param functionId the function identifier
         * @return array containing [isHit, resultPayload, exceptionPayload], or null if miss
         */
        public Object[] matchNextOrClearSubsequentCallResult(String functionId) {
            if (currentCallIndex < recoveryCallResults.size()) {
                CallResult result = recoveryCallResults.get(currentCallIndex);

                if (result.matches(functionId)) {
                    if (result.isPending()) {
                        LOG.debug(
                                "Pending CallResult at index {} treated as cache miss: "
                                        + "functionId={}",
                                currentCallIndex,
                                functionId);
                        return null;
                    }
                    LOG.debug(
                            "CallResult hit at index {}: functionId={}",
                            currentCallIndex,
                            functionId);
                    currentCallIndex++;
                    return new Object[] {
                        true, result.getResultPayload(), result.getExceptionPayload()
                    };
                } else {
                    LOG.warn(
                            "Non-deterministic call detected at index {}: expected functionId={}, "
                                    + "but got functionId={}. "
                                    + "Clearing subsequent results.",
                            currentCallIndex,
                            result.getFunctionId(),
                            functionId);
                    clearCallResultsFromCurrentIndex();
                }
            }
            return null;
        }

        /**
         * Records a completed call and persists the ActionState.
         *
         * @param functionId the function identifier
         * @param resultPayload the serialized result (null if exception)
         * @param exceptionPayload the serialized exception (null if success)
         */
        public void recordCallCompletion(
                String functionId, byte[] resultPayload, byte[] exceptionPayload) {
            CallResult callResult = new CallResult(functionId, resultPayload, exceptionPayload);

            actionState.addCallResult(callResult);
            recoveryCallResults.add(callResult);
            persistActionState();

            LOG.debug(
                    "Recorded and persisted CallResult at index {}: functionId={}",
                    currentCallIndex,
                    functionId);

            currentCallIndex++;
        }

        /**
         * Appends and persists a pending slot for the current call index.
         *
         * <p>This reserves the current slot for a reconcilable durable call but does not advance
         * {@code currentCallIndex}.
         */
        public void appendPendingCall(String functionId) {
            if (currentCallIndex != recoveryCallResults.size()) {
                throw new IllegalStateException(
                        String.format(
                                "Cannot append pending call at index %s when a persisted slot "
                                        + "already exists",
                                currentCallIndex));
            }

            CallResult pending = CallResult.pending(functionId);
            actionState.addCallResult(pending);
            recoveryCallResults.add(pending);
            persistActionState();

            LOG.debug(
                    "Recorded and persisted pending CallResult at index {}: functionId={}",
                    currentCallIndex,
                    functionId);
        }

        public void reservePendingBatch(List<String> functionIds) {
            for (int i = 0; i < functionIds.size(); i++) {
                CallResult pending = CallResult.pending(functionIds.get(i));
                actionState.addCallResult(pending);
                recoveryCallResults.add(pending);
            }
            persistActionState();
        }

        /**
         * Replaces the current persisted slot with a terminal call result and advances the current
         * call index.
         */
        public void finalizeCurrentCall(
                String functionId, byte[] resultPayload, byte[] exceptionPayload) {
            finalizeCallAt(currentCallIndex, functionId, resultPayload, exceptionPayload);
            currentCallIndex++;
        }

        public void finalizeCallAt(
                int index, String functionId, byte[] resultPayload, byte[] exceptionPayload) {
            CallResult current = getCallResultAt(index);
            if (current == null) {
                throw new IllegalStateException(
                        String.format(
                                "Cannot finalize call at index %s because no persisted slot exists",
                                index));
            }
            if (!current.matches(functionId)) {
                throw new IllegalStateException(
                        String.format(
                                "Cannot finalize call at index %s because the persisted slot does not match functionId=%s",
                                index, functionId));
            }
            if (!current.isPending()) {
                throw new IllegalStateException(
                        String.format(
                                "Cannot finalize call at index %s because the persisted slot is not pending",
                                index));
            }

            CallResult terminal = new CallResult(functionId, resultPayload, exceptionPayload);
            actionState.replaceCallResult(index, terminal);
            recoveryCallResults.set(index, terminal);
            persistActionState();

            LOG.debug(
                    "Finalized and persisted CallResult at index {}: functionId={}",
                    index,
                    functionId);
        }

        public void advanceCallIndexBy(int count) {
            currentCallIndex += count;
        }

        /**
         * Clears persisted call results from the current index onward and persists the truncated
         * state immediately.
         */
        public void clearCallResultsFromCurrentIndexAndPersist() {
            clearCallResultsFromCurrentIndex();
            persistActionState();
        }

        public void clearCallResultsFromAndPersist(int index) {
            clearCallResultsFrom(index);
            persistActionState();
        }

        public void clearCallResultsFrom(int index) {
            actionState.clearCallResultsFrom(index);
            recoveryCallResults =
                    new ArrayList<>(
                            recoveryCallResults.subList(
                                    0, Math.min(index, recoveryCallResults.size())));
        }

        private void clearCallResultsFromCurrentIndex() {
            clearCallResultsFrom(currentCallIndex);
        }

        private void persistActionState() {
            persister.persist(key, sequenceNumber, action, event, actionState);
        }
    }

    /**
     * Resource/configuration environment selected independently of subgraph event routing. A chat
     * invocation may reuse its caller's environment without admitting the caller's event listeners.
     * This object has no invocation counters, result buffer, or memory journal.
     *
     * <p>The call is a scope on the one shared context rather than a separate context object per
     * call, so the language machinery (continuation / Python awaitable) does not have to be
     * duplicated per scope.
     */
    public static final class ResourceScope {

        private final AgentPlan childPlan;
        private final ResourceCache childResourceCache;
        private final BuiltInMetrics builtInMetrics;

        public ResourceScope(
                FlinkAgentsMetricGroupImpl agentMetricGroup,
                AgentPlan childPlan,
                ResourceCache childResourceCache) {
            this.childPlan = childPlan;
            this.childResourceCache = childResourceCache;
            this.builtInMetrics =
                    new BuiltInMetrics(
                            agentMetricGroup,
                            childPlan,
                            toolName ->
                                    childResourceCache.hasResource(toolName, ResourceType.TOOL));
        }

        public AgentPlan getChildPlan() {
            return childPlan;
        }

        public ResourceCache getChildResourceCache() {
            return childResourceCache;
        }

        @Nullable
        public String getScopeName() {
            return childResourceCache.getScope();
        }

        public BuiltInMetrics getBuiltInMetrics() {
            return builtInMetrics;
        }
    }
}
