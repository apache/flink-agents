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
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.Serializable;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * This class represents a task related to the execution of an action in {@link
 * ActionExecutionOperator}.
 *
 * <p>An action is split into multiple code blocks, and each code block is represented by an {@code
 * ActionTask}. You can call {@link #invoke()} to execute a code block and obtain invoke result
 * {@link ActionTaskResult}. If the action contains additional code blocks, you can obtain the next
 * {@code ActionTask} via {@link ActionTaskResult#getGeneratedActionTask()} and continue executing
 * it.
 */
public abstract class ActionTask implements Serializable {

    private static final long serialVersionUID = 1L;

    protected static final Logger LOG = LoggerFactory.getLogger(ActionTask.class);

    protected final Object key;
    protected final Event event;
    protected final Action action;
    protected final boolean isSubgraphEvent;
    /** Stable identifier for observations produced by this logical action execution. */
    protected String observationId;

    protected TraceContext traceContext;

    private boolean executionStartedNotified;
    /**
     * The sequence number of the input record that triggered this task, counted per key by {@link
     * OperatorStateManager#initOrIncSequenceNumber}. Every task generated while processing one
     * record inherits the same number, so the number identifies the record rather than the task.
     */
    protected final long sequenceNumber;

    /**
     * Since RunnerContextImpl contains references to the Operator and state, it should not be
     * serialized and included in the state with ActionTask. Instead, we should check if a valid
     * RunnerContext exists before each ActionTask invocation and create a new one if necessary.
     */
    protected transient RunnerContextImpl runnerContext;

    public ActionTask(Object key, Event event, Action action, long sequenceNumber) {
        this(
                key,
                event,
                action,
                sequenceNumber,
                UUID.randomUUID().toString(),
                TraceContext.forAction(null, action.getName(), event.getId().toString()));
    }

    protected ActionTask(
            Object key, Event event, Action action, long sequenceNumber, String observationId) {
        this(
                key,
                event,
                action,
                sequenceNumber,
                observationId,
                TraceContext.forAction(null, action.getName(), event.getId().toString()));
    }

    protected ActionTask(
            Object key,
            Event event,
            Action action,
            long sequenceNumber,
            TraceContext traceContext) {
        this(key, event, action, sequenceNumber, UUID.randomUUID().toString(), traceContext);
    }

    protected ActionTask(
            Object key,
            Event event,
            Action action,
            long sequenceNumber,
            String observationId,
            TraceContext traceContext) {
        this.key = key;
        this.event = event;
        this.action = action;
        this.sequenceNumber = sequenceNumber;
        this.isSubgraphEvent = event instanceof SubgraphEvent;
        this.observationId = Objects.requireNonNull(observationId, "observationId");
        this.traceContext = Objects.requireNonNull(traceContext, "traceContext must not be null");
    }

    public RunnerContextImpl getRunnerContext() {
        return runnerContext;
    }

    public void setRunnerContext(RunnerContextImpl runnerContext) {
        this.runnerContext = runnerContext;
    }

    public Object getKey() {
        return key;
    }

    public Event getEvent() {
        return event;
    }

    public Action getAction() {
        return action;
    }

    public long getSequenceNumber() {
        return sequenceNumber;
    }

    public boolean isSubgraphEvent() {
        return isSubgraphEvent;
    }

    /** Returns the delegate event for action invocation, unwrapping SubgraphEvent if needed. */
    public Event getDelegateEvent() {
        if (event instanceof SubgraphEvent) {
            return ((SubgraphEvent) event).getDelegate();
        }
        return event;
    }

    public String getObservationId() {
        if (observationId == null) {
            // Tasks restored from state written before observation IDs were introduced have no
            // value for this field. Assign one before the task is invoked or checkpointed again.
            observationId = UUID.randomUUID().toString();
        }
        return observationId;
    }

    public TraceContext getTraceContext() {
        return traceContext;
    }

    void inheritLifecycleState(ActionTask source) {
        if (source == this) {
            return;
        }
        this.executionStartedNotified = source.executionStartedNotified;
    }

    /** A restored task re-enters the Action body under the restored run attempt. */
    void restartExecution(@Nullable String parentExecutionId) {
        traceContext = traceContext.restartAction(executionStartedNotified, parentExecutionId);
        executionStartedNotified = false;
    }

    /** Returns whether listeners have been notified for this attempt. */
    boolean isExecutionStartedNotified() {
        return executionStartedNotified;
    }

    /** Marks the execution start notification as delivered. */
    void markExecutionStartedNotified() {
        executionStartedNotified = true;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ActionTask other = (ActionTask) o;
        return Objects.equals(this.key, other.key)
                && Objects.equals(this.event, other.event)
                && Objects.equals(this.action, other.action)
                && Objects.equals(this.getObservationId(), other.getObservationId())
                && Objects.equals(this.traceContext, other.traceContext);
    }

    @Override
    public int hashCode() {
        return Objects.hash(key, event, action, getObservationId(), traceContext);
    }

    /** Invokes the action task. */
    public abstract ActionTaskResult invoke(
            ClassLoader userCodeClassLoader, PythonActionExecutor executor) throws Exception;

    /** Validates that output Events have identities distinct from the triggering Event. */
    List<Event> validateOutputEvents(List<Event> outputEvents) {
        for (Event outputEvent : outputEvents) {
            if (Objects.equals(outputEvent.getId(), event.getId())) {
                throw new IllegalArgumentException(
                        "Action '"
                                + action.getName()
                                + "' cannot emit its triggering Event "
                                + event.getId()
                                + "; output Event IDs must differ from the triggering Event ID.");
            }
        }
        return outputEvents;
    }

    public class ActionTaskResult {
        private final boolean finished;
        private final List<Event> outputEvents;
        private final Optional<ActionTask> generatedActionTaskOpt;

        public ActionTaskResult(
                boolean finished,
                List<Event> outputEvents,
                @Nullable ActionTask generatedActionTask) {
            this.finished = finished;
            this.outputEvents = validateOutputEvents(outputEvents);
            this.generatedActionTaskOpt = Optional.ofNullable(generatedActionTask);
        }

        public boolean isFinished() {
            return finished;
        }

        public List<Event> getOutputEvents() {
            return outputEvents;
        }

        public Optional<ActionTask> getGeneratedActionTask() {
            return generatedActionTaskOpt;
        }

        @Override
        public String toString() {
            return "ActionTaskResult{"
                    + "finished="
                    + finished
                    + ", outputEvents="
                    + outputEvents
                    + ", generatedActionTaskOpt="
                    + generatedActionTaskOpt
                    + '}';
        }
    }
}
