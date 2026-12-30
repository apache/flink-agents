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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventContext;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.listener.EventListener;
import org.apache.flink.agenticstreams.api.logger.TraceLogger;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.condition.ActionMatcher;
import org.apache.flink.agenticstreams.runtime.metrics.BuiltInMetrics;
import org.apache.flink.agenticstreams.runtime.operator.queue.SegmentedQueue;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonOutputConverter;
import org.apache.flink.agenticstreams.runtime.tracelog.TraceLogWriter;
import org.apache.flink.agenticstreams.runtime.utils.EventUtil;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.streaming.api.operators.StreamingRuntimeContext;
import org.apache.flink.streaming.api.watermark.Watermark;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.types.Row;
import org.apache.flink.util.FlinkException;
import org.apache.flink.util.InstantiationUtil;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

import static org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions.EVENT_LISTENERS;
import static org.apache.flink.util.Preconditions.checkState;

/**
 * Handles event-side concerns for {@link ActionExecutionOperator}: input/output transformation
 * between Java/Python representations, action lookup against the {@link AgentPlan}, Trace Log
 * writing, event-listener notification, and watermark draining via the per-key segment queue.
 *
 * <p>Owned state:
 *
 * <ul>
 *   <li>The shared {@link TraceLogWriter} owned by the operator.
 *   <li>The list of registered {@link EventListener}s.
 *   <li>A reused {@link StreamRecord} used to emit outputs without per-record allocation.
 *   <li>The {@link SegmentedQueue} that orders watermarks behind in-flight keys so a watermark is
 *       only emitted once all keys ahead of it have finished.
 *   <li>The late-bound {@link BuiltInMetrics} provided in {@link #open(BuiltInMetrics)}.
 * </ul>
 *
 * <p>Lifecycle: instantiated in the operator constructor (which decides {@link #inputIsJava}).
 * {@link #open(BuiltInMetrics)} runs from the operator's {@code open()} once metrics are available.
 *
 * <p>Design constraint: package-private; no manager-to-manager held references.
 *
 * @param <IN> input record type
 * @param <OUT> output record type
 */
class EventRouter<IN, OUT> {

    private final boolean inputIsJava;
    private final PythonOutputConverter pythonOutputConverter;
    private final TraceLogWriter traceLogWriter;
    private final List<EventListener> eventListeners;
    private final AgentPlan agentPlan;

    /** Handles event-to-action matching, including condition expressions. */
    private final ActionMatcher actionMatcher;

    /**
     * Class of the output type declared on the agent operator, or {@code null} when no check
     * applies. Only set for Java pipelines whose declared type is narrower than {@code Object}.
     */
    private final @Nullable Class<?> declaredOutputClass;

    private StreamRecord<OUT> reusedStreamRecord;
    private SegmentedQueue keySegmentQueue;
    private BuiltInMetrics builtInMetrics;

    EventRouter(AgentPlan agentPlan, boolean inputIsJava) {
        this(agentPlan, inputIsJava, TraceLogWriter.create(agentPlan));
    }

    @VisibleForTesting
    EventRouter(AgentPlan agentPlan, boolean inputIsJava, TraceLogger traceLogger) {
        this(agentPlan, inputIsJava, TraceLogWriter.forTraceLogger(traceLogger));
    }

    EventRouter(AgentPlan agentPlan, boolean inputIsJava, TraceLogWriter traceLogWriter) {
        this(agentPlan, inputIsJava, traceLogWriter, null);
    }

    /**
     * Creates a router for an agent operator.
     *
     * <p>On Python pipelines, a declared output type converts the decoded payload in Java; without
     * one, outputs stay cloudpickle bytes. On Java pipelines, outputs are checked against the
     * declared type's class; {@code Object} and primitive classes disable the check, since every
     * non-null payload satisfies the former and payloads are never primitives.
     *
     * @param declaredOutputType the output type declared on the agent operator, or {@code null} if
     *     none was declared.
     */
    EventRouter(
            AgentPlan agentPlan,
            boolean inputIsJava,
            TraceLogWriter traceLogWriter,
            @Nullable TypeInformation<?> declaredOutputType) {
        this.agentPlan = agentPlan;
        this.inputIsJava = inputIsJava;
        this.pythonOutputConverter =
                inputIsJava || declaredOutputType == null
                        ? null
                        : new PythonOutputConverter(declaredOutputType);
        Class<?> declaredClass =
                declaredOutputType == null ? null : declaredOutputType.getTypeClass();
        boolean checkable =
                inputIsJava
                        && declaredClass != null
                        && declaredClass != Object.class
                        && !declaredClass.isPrimitive();
        this.declaredOutputClass = checkable ? declaredClass : null;
        this.traceLogWriter = traceLogWriter;
        this.eventListeners = new ArrayList<>();
        this.actionMatcher = new ActionMatcher(agentPlan);
    }

    /**
     * Initializes mutable runtime state that depends on metrics being available.
     *
     * <p>Allocates the reused stream record and the segmented watermark queue, and stores the
     * supplied {@link BuiltInMetrics} for use in {@link #notifyEventProcessed(Event,
     * TraceContext)}. Called from the operator's {@code open()} once metric groups are constructed.
     *
     * @param builtInMetrics the operator's built-in metrics handle.
     */
    void open(BuiltInMetrics builtInMetrics) {
        this.reusedStreamRecord = new StreamRecord<>(null);
        this.keySegmentQueue = new SegmentedQueue();
        this.builtInMetrics = builtInMetrics;
    }

    /**
     * Initializes the {@link EventListener}s configured for this agent.
     *
     * @throws RuntimeException if any listener class fails to instantiate.
     */
    void initEventListeners(StreamingRuntimeContext runtimeContext) {
        final List<String> eventListenerClassList = agentPlan.getConfig().get(EVENT_LISTENERS);
        if (eventListenerClassList == null || eventListenerClassList.isEmpty()) {
            return;
        }

        final ClassLoader userCodeClassLoader = runtimeContext.getUserCodeClassLoader();
        final List<EventListener> eventListeners = new ArrayList<>();
        for (String listenerClassName : eventListenerClassList) {
            try {
                eventListeners.add(
                        InstantiationUtil.instantiate(
                                listenerClassName, EventListener.class, userCodeClassLoader));
            } catch (FlinkException e) {
                throw new RuntimeException(
                        "Failed to instantiate EventListener: " + listenerClassName, e);
            }
        }
        this.eventListeners.addAll(eventListeners);
    }

    /**
     * Wraps an incoming record into an {@link Event} suitable for action dispatch.
     *
     * <p>Java pipelines wrap the raw input directly into a Java {@link InputEvent}. Python
     * pipelines expect a two-field {@link Row} where the first field is the key and the second is
     * the actual payload; the payload is converted to a Python event via the supplied {@link
     * PythonActionExecutor}.
     *
     * @param input the raw input record.
     * @param pythonActionExecutor the Python action executor (used only when input originates from
     *     Python).
     * @return the wrapped input event.
     */
    @SuppressWarnings("unchecked")
    Event wrapToInputEvent(IN input, PythonActionExecutor pythonActionExecutor) throws Exception {
        if (inputIsJava) {
            return new InputEvent(input);
        } else {
            // the input data must originate from Python and be of type Row with two fields — the
            // first representing the key, and the second representing the actual data payload.
            checkState(input instanceof Row && ((Row) input).getArity() == 2);
            return pythonActionExecutor.wrapToInputEvent(((Row) input).getField(1));
        }
    }

    /**
     * Extracts the downstream output payload from an output {@link Event}.
     *
     * <p>Dispatch is by pipeline wire format, not action language:
     *
     * <ul>
     *   <li>Java pipelines ({@code inputIsJava}) emit the raw payload directly.
     *   <li>Python pipelines with a supported declared type convert the decoded payload in Java.
     *   <li>Other Python pipelines emit cloudpickle bytes for downstream decoding.
     * </ul>
     *
     * @param event the output event (must satisfy {@link EventUtil#isOutputEvent(Event)}).
     * @param pythonActionExecutor used only for Python pipelines retaining pickle output.
     * @return the typed output payload.
     * @throws IllegalStateException if a Java payload does not match the declared output type.
     */
    @SuppressWarnings("unchecked")
    OUT getOutputFromOutputEvent(Event event, PythonActionExecutor pythonActionExecutor) {
        checkState(EventUtil.isOutputEvent(event));
        OutputEvent typedEvent =
                (event instanceof OutputEvent) ? (OutputEvent) event : OutputEvent.fromEvent(event);
        if (inputIsJava) {
            Object output = typedEvent.getOutput();
            checkDeclaredOutputType(output);
            return (OUT) output;
        }
        try {
            if (pythonOutputConverter != null) {
                return (OUT) pythonOutputConverter.convert(typedEvent.getOutput());
            }
            String eventJson = new ObjectMapper().writeValueAsString(typedEvent);
            return (OUT) pythonActionExecutor.getOutputFromOutputEvent(eventJson);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to extract output from event: " + event.getType(), e);
        }
    }

    /**
     * Rejects a Java output payload that is not an instance of the declared output type.
     *
     * <p>A {@code null} payload is passed through unchanged; whether it is accepted is left to the
     * declared type's serializer.
     *
     * @throws IllegalStateException if the payload does not match the declared output type.
     */
    private void checkDeclaredOutputType(Object output) {
        if (declaredOutputClass == null
                || output == null
                || declaredOutputClass.isInstance(output)) {
            return;
        }
        throw new IllegalStateException(
                String.format(
                        "Agent '%s' emitted an output of type %s, but the agent output type was"
                                + " declared as %s. Emit %s instances from the agent's actions,"
                                + " or declare a matching output type with toDataStream(...) /"
                                + " toTable(...).",
                        agentPlan.getAgentName(),
                        output.getClass().getName(),
                        declaredOutputClass.getName(),
                        declaredOutputClass.getSimpleName()));
    }

    List<Action> getActionsTriggeredBy(Event event) {
        return actionMatcher.match(event);
    }

    /**
     * Notifies the configured event sinks (logger, listeners, metrics) that an event was processed.
     *
     * <p>If trace logging is enabled, appends and immediately flushes the event best-effort. Then
     * notifies every registered {@link EventListener}. Finally increments the {@code
     * eventProcessed} built-in metric. The trace logger is flushed per call as a temporary measure
     * pending a batched flush mechanism.
     *
     * @param event the event that was just processed.
     * @param eventTraceContext the context identifying this Event, with its type, ID, and available
     *     run and source references already populated.
     */
    void notifyEventProcessed(Event event, TraceContext eventTraceContext) throws Exception {
        EventContext eventContext = new EventContext(event);
        traceLogWriter.appendAndFlush(
                TraceRecord.create(eventTraceContext, null, null, event.getAttributes()));
        if (eventListeners != null) {
            // Notify all registered event listeners about the event.
            for (EventListener listener : eventListeners) {
                listener.onEventProcessed(eventContext, event);
            }
        }
        builtInMetrics.markEventProcessed();
    }

    /** Returns the next watermark whose preceding inputs have finished, or null. */
    @Nullable
    Watermark pollEligibleWatermark() {
        return keySegmentQueue.popOldestWatermark();
    }

    SegmentedQueue getKeySegmentQueue() {
        return keySegmentQueue;
    }

    StreamRecord<OUT> getReusedStreamRecord() {
        return reusedStreamRecord;
    }

    @VisibleForTesting
    @Nullable
    TraceLogger getTraceLogger() {
        return traceLogWriter.getTraceLogger();
    }

    @VisibleForTesting
    void addEventListener(EventListener listener) {
        eventListeners.add(listener);
    }
}
