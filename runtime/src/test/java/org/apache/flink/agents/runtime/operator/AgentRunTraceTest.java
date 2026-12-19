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
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.configuration.AgentConfigOptions;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.context.TimerMode;
import org.apache.flink.agents.api.logger.LoggerType;
import org.apache.flink.agents.api.logger.TraceLogTarget;
import org.apache.flink.agents.api.logger.TraceLoggerFactory;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.subagent.SubagentResult;
import org.apache.flink.agents.api.subagent.SubagentSetup;
import org.apache.flink.agents.api.trace.ExecutionReporters;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.InMemoryActionStateStore;
import org.apache.flink.agents.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agents.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperatorTest.RecordingTraceLogger;
import org.apache.flink.agents.runtime.timer.TimerOperation;
import org.apache.flink.agents.runtime.tracelog.Slf4jTraceLogger;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.api.operators.Output;
import org.apache.flink.streaming.api.watermark.Watermark;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/** Exercises Agent Run observations at operator boundaries, including both scheduling engines. */
@Timeout(30)
public class AgentRunTraceTest {
    @BeforeEach
    void capture() {
        RecordingTraceLogger.reset();
        TraceLoggerFactory.registerFactory(LoggerType.SLF4J, config -> new RecordingTraceLogger());
    }

    @AfterEach
    void restore() {
        TraceLoggerFactory.registerFactory(LoggerType.SLF4J, Slf4jTraceLogger::new);
    }

    public static void work(Event event, RunnerContext ctx) throws Exception {
        if ("tick".equals(event.getType())) {
            ctx.sendEvent(new OutputEvent("tick"));
            return;
        }
        if ("pollTick".equals(event.getType())) {
            ExecutionReporters.failed(
                    ctx, "call-1", "custom", "lookup", new Exception("rejected"), "invalid");
            ExecutionReporters.failed(
                    ctx, "call-2", "custom", "lookup", new Exception("rejected"), "invalid");
            ctx.sendEvent(new OutputEvent("polled"));
            return;
        }
        String input = (String) InputEvent.fromEvent(event).getInput();
        switch (input) {
            case "soft":
                for (int i = 0; i < 2; i++) {
                    ExecutionReporters.failed(
                            ctx, "call", "custom", "lookup", new Exception("rejected"), "invalid");
                }
                ctx.sendEvent(new OutputEvent("one"));
                ctx.sendEvent(new OutputEvent("two"));
                break;
            case "pollRetry":
                for (int i = 0; i < 2; i++) {
                    ExecutionReporters.failed(
                            ctx,
                            "call-1",
                            "custom",
                            "lookup",
                            new Exception("rejected"),
                            "invalid");
                }
                ctx.registerTimerAt(
                        "poll",
                        Instant.ofEpochMilli(10),
                        new Event("pollTick"),
                        TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER);
                break;
            case "hard":
                throw new LinkageError("fatal");
            case "wait":
                ctx.registerTimerAt(
                        "wait",
                        Instant.ofEpochMilli(10),
                        new Event("tick"),
                        TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER);
                break;
            case "timers":
                ctx.registerTimerAt(
                        "timer",
                        Instant.ofEpochMilli(10),
                        new Event("tick"),
                        TimerMode.TRIGGER_AFTER_CURRENT_RUN);
                ctx.registerEventTimeTimer(
                        "watermark", Instant.ofEpochMilli(20), new Event("tick"));
                break;
            case "queuedTimer":
                ctx.registerTimerAt(
                        "timer",
                        Instant.ofEpochMilli(10),
                        new InputEvent("drop"),
                        TimerMode.TRIGGER_AFTER_CURRENT_RUN);
                ctx.registerTimerAt(
                        "wait",
                        Instant.ofEpochMilli(20),
                        new Event("tick"),
                        TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER);
                break;
            case "drop":
                break;
            default:
                ctx.sendEvent(new OutputEvent(input));
        }
    }

    private static AgentPlan plan(boolean parallel, boolean all) throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        if (all) {
            config.set(AgentConfigOptions.TRACE_LOG_TARGETS, List.of(TraceLogTarget.all()));
        }
        Action action =
                new Action(
                        "work",
                        new JavaFunction(
                                AgentRunTraceTest.class,
                                "work",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        List.of(InputEvent.EVENT_TYPE, "tick", "pollTick"));
        return new AgentPlan(Map.of("work", action), Map.of(), config, "orders");
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, String, Object> harness(
            AgentPlan plan) throws Exception {
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new ActionExecutionOperatorFactory<>(plan, true), value -> 0L, Types.LONG);
    }

    private static ActionExecutionOperator<?, ?> operator(
            KeyedOneInputStreamOperatorTestHarness<?, ?, ?> h) {
        return (ActionExecutionOperator<?, ?>) h.getOperator();
    }

    private static FlinkAgentsMetricGroupImpl metrics(ActionExecutionOperator<?, ?> operator)
            throws Exception {
        Field field = ActionExecutionOperator.class.getDeclaredField("metricGroup");
        field.setAccessible(true);
        return (FlinkAgentsMetricGroupImpl) field.get(operator);
    }

    private static List<TraceRecord> runs() {
        return RecordingTraceLogger.records().stream()
                .filter(record -> "agent_run".equals(record.getContext().getEntityType()))
                .collect(Collectors.toList());
    }

    private static TraceRecord assertAttempt(List<TraceRecord> records, String status) {
        assertThat(records).extracting(TraceRecord::getStatus).containsExactly("started", status);
        TraceRecord start = records.get(0);
        TraceRecord terminal = records.get(1);
        assertThat(start.getDurationMs()).isNull();
        assertThat(terminal.getDurationMs()).isPositive();
        assertThat(start.getContext().getExecutionId())
                .isNotBlank()
                .isEqualTo(terminal.getContext().getExecutionId());
        assertThat(start.getContext().getInputRunId())
                .isNotBlank()
                .isEqualTo(terminal.getContext().getInputRunId());
        assertThat(terminal.getContext().getParentExecutionId()).isNull();
        assertThat(terminal.getContext().getEntityMetadata())
                .containsAllEntriesOf(start.getContext().getEntityMetadata());
        return terminal;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void defaultTargetsSummarizeHiddenCallsAndCountAnExecutionOnlyOnce(boolean parallel)
            throws Exception {
        try (var h = harness(plan(parallel, false))) {
            h.open();
            h.processElement(new StreamRecord<>("soft"));
            h.processElement(new StreamRecord<>("drop"));
            operator(h).waitInFlightEventsFinished();
            assertThat(h.extractOutputValues()).containsExactly("one", "two");
            assertThat(RecordingTraceLogger.records())
                    .extracting(r -> r.getContext().getEntityType())
                    .containsOnly("event", "agent_run");
            List<TraceRecord> attempts = runs();
            assertThat(attempts).hasSize(4);
            TraceRecord first = assertAttempt(attempts.subList(0, 2), "success");
            TraceRecord second = assertAttempt(attempts.subList(2, 4), "success");
            assertThat(first.getContext().getEntityName()).isEqualTo("orders");
            assertThat(first.getContext().getEntityMetadata())
                    .containsEntry("triggerType", "input")
                    .containsEntry("rootEventType", InputEvent.EVENT_TYPE)
                    .containsEntry(
                            "rootEventId",
                            RecordingTraceLogger.records()
                                    .get(1)
                                    .getContext()
                                    .getEntityMetadata()
                                    .get("eventId"))
                    .containsEntry("actionExecutionCount", 1L)
                    .containsEntry("outputEventCount", 2L)
                    .containsEntry("failedExecutionCount", 1L)
                    .containsEntry("reusedExecutionCount", 0L)
                    .doesNotContainKeys("recovered", "abortScope", "failedExecutionId");
            assertThat(second.getContext().getInputRunId())
                    .isNotEqualTo(first.getContext().getInputRunId());
            assertThat(second.getContext().getEntityMetadata())
                    .containsEntry("outputEventCount", 0L)
                    .containsEntry("failedExecutionCount", 0L);
            assertThat((Double) second.getContext().getEntityMetadata().get("queueDurationMs"))
                    .isPositive();
            assertThat(operator(h).getOperatorStateManager().getRunTraceState().isEmpty()).isTrue();
            FlinkAgentsMetricGroupImpl metrics = metrics(operator(h));
            assertThat(metrics.getCounter("numOfInputRunsSucceeded").getCount()).isEqualTo(2L);
            assertThat(metrics.getCounter("numOfInputRunsFailed").getCount()).isZero();
            assertThat(metrics.getCounter("numOfActionsExecuted").getCount()).isEqualTo(2L);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unnamedRunWithoutActionsStillCompletes(boolean parallel) throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        try (var h = harness(new AgentPlan(Map.of(), Map.of(), config))) {
            h.open();
            h.processElement(new StreamRecord<>("no matches"));
            operator(h).waitInFlightEventsFinished();
            TraceRecord terminal = assertAttempt(runs(), "success");
            assertThat(terminal.getContext().getEntityName()).isEqualTo("_agent_run");
            assertThat(terminal.getContext().getEntityMetadata())
                    .containsEntry("outputEventCount", 0L)
                    .containsEntry("actionExecutionCount", 0L);
        }
    }

    private static void assertNoActiveRun(ActionExecutionOperator<?, ?> op) {
        assertThat(op).extracting("inFlightInputRecords").isEqualTo(0);
        assertThat(op).extracting("activeRuns").isEqualTo(Map.of());
        Watermark mark = new Watermark(50);
        op.getEventRouter().getKeySegmentQueue().addWatermark(mark);
        assertThat(op.getEventRouter().pollEligibleWatermark()).isEqualTo(mark);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void stateReadOrReplayFailureDoesNotInventAnActionExecution(boolean parallel, boolean replay)
            throws Exception {
        InMemoryActionStateStore store =
                new InMemoryActionStateStore(false) {
                    @Override
                    public ActionState get(Object key, long seq, Action action, Event event)
                            throws IOException {
                        if (!replay) {
                            throw new IOException("state read failed");
                        }
                        // Validate the persisted output before reporting a completed Action reused.
                        ActionState invalid = new ActionState(event);
                        invalid.addEvent(event);
                        invalid.markCompleted();
                        return invalid;
                    }
                };
        try (var h =
                new KeyedOneInputStreamOperatorTestHarness<Long, String, Object>(
                        new ActionExecutionOperatorFactory<>(plan(parallel, true), true, store),
                        value -> 0L,
                        Types.LONG)) {
            h.open();
            h.processElement(new StreamRecord<>("drop"));
            assertThatThrownBy(operator(h)::waitInFlightEventsFinished)
                    .rootCause()
                    .hasMessageContaining(
                            replay ? "cannot emit its triggering Event" : "state read failed");
            assertThat(RecordingTraceLogger.records())
                    .noneMatch(r -> "action".equals(r.getContext().getEntityType()));
            TraceRecord failure = assertAttempt(runs(), "failed");
            assertThat(failure.getContext().getEntityMetadata())
                    .containsEntry("abortScope", "framework")
                    .containsEntry("actionExecutionCount", 0L)
                    .containsEntry("failedExecutionCount", 0L)
                    .doesNotContainKey("failedExecutionId");
            assertNoActiveRun(operator(h));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actionCompletionFailureIsAttributedToTheStartedAttempt(boolean parallel) throws Exception {
        try (var h = harness(plan(parallel, true))) {
            h.open();
            operator(h)
                    .addTaskLifecycleListener(
                            new TaskLifecycleListener() {
                                @Override
                                public void onActionFinishing(ActionTask task) {
                                    throw new IllegalStateException("completion contract");
                                }
                            });
            h.processElement(new StreamRecord<>("drop"));
            assertThatThrownBy(operator(h)::waitInFlightEventsFinished)
                    .rootCause()
                    .hasMessage("completion contract");
            List<TraceRecord> action =
                    RecordingTraceLogger.records().stream()
                            .filter(r -> "action".equals(r.getContext().getEntityType()))
                            .collect(Collectors.toList());
            assertThat(action)
                    .extracting(TraceRecord::getStatus)
                    .containsExactly("started", "failed");
            assertThat(action.get(1).getDurationMs()).isPositive();
            TraceRecord failure = assertAttempt(runs(), "failed");
            assertThat(failure.getProblemCategory()).isEqualTo("action_execution_failed");
            assertThat(failure.getContext().getEntityMetadata())
                    .containsEntry("abortScope", "action")
                    .containsEntry("failedExecutionId", action.get(1).getContext().getExecutionId())
                    .containsEntry("failedExecutionCount", 1L);
            assertNoActiveRun(operator(h));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actionErrorAbortsExactlyOneAttempt(boolean parallel) throws Exception {
        try (var h = harness(plan(parallel, true))) {
            h.open();
            h.processElement(new StreamRecord<>("hard"));
            assertThatThrownBy(operator(h)::waitInFlightEventsFinished)
                    .rootCause()
                    .hasMessage("fatal");
            TraceRecord failed = assertAttempt(runs(), "failed");
            assertThat(failed.getProblemCategory()).isEqualTo("action_execution_failed");
            TraceRecord action =
                    RecordingTraceLogger.records().stream()
                            .filter(
                                    r ->
                                            "action".equals(r.getContext().getEntityType())
                                                    && "failed".equals(r.getStatus()))
                            .findFirst()
                            .orElseThrow();
            assertThat(failed.getContext().getEntityMetadata())
                    .containsEntry("abortScope", "action")
                    .containsEntry("failedExecutionId", action.getContext().getExecutionId())
                    .containsEntry("failedExecutionCount", 1L);
            assertThat(failed.getAttributes())
                    .containsEntry("errorType", LinkageError.class.getName())
                    .containsEntry("errorMessage", "fatal");
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsFailed").getCount()).isOne();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @SuppressWarnings("unchecked")
    void outputFailureDoesNotChangeACompletedAction(boolean parallel, boolean collect)
            throws Exception {
        ActionExecutionOperatorFactory<String, Long> factory =
                new ActionExecutionOperatorFactory<>(plan(parallel, true), true);
        if (!collect) {
            factory.setOutputType(Types.LONG, new ExecutionConfig());
        }
        try (var h =
                new KeyedOneInputStreamOperatorTestHarness<Long, String, Long>(
                        factory, value -> 0L, Types.LONG)) {
            h.open();
            if (collect) {
                Output<StreamRecord<Long>> output = mock(Output.class);
                doThrow(new LinkageError("collect failed")).when(output).collect(any());
                Field field = AbstractStreamOperator.class.getDeclaredField("output");
                field.setAccessible(true);
                field.set(h.getOperator(), output);
            }
            h.processElement(new StreamRecord<>("text"));
            assertThatThrownBy(operator(h)::waitInFlightEventsFinished)
                    .rootCause()
                    .hasMessageContaining(collect ? "collect failed" : "declared as");
            TraceRecord failed = assertAttempt(runs(), "failed");
            assertThat(failed.getProblemCategory()).isEqualTo("framework_execution_failed");
            assertThat(failed.getContext().getEntityMetadata())
                    .containsEntry("abortScope", "framework")
                    .containsEntry("outputEventCount", 1L)
                    .containsEntry("failedExecutionCount", 0L)
                    .doesNotContainKey("failedExecutionId");
            assertThat(RecordingTraceLogger.records())
                    .filteredOn(r -> "action".equals(r.getContext().getEntityType()))
                    .extracting(TraceRecord::getStatus)
                    .containsExactly("started", "success");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failingNextAdmissionCannotFailThePreviousRun(boolean parallel) throws Exception {
        try (var h = harness(plan(parallel, false))) {
            h.open();
            operator(h)
                    .addTaskLifecycleListener(
                            new TaskLifecycleListener() {
                                private int starts;

                                @Override
                                public void onRecordStart(Object key) {
                                    if (++starts == 2) {
                                        throw new LinkageError("second input");
                                    }
                                }
                            });
            h.processElement(new StreamRecord<>("first"));
            h.processElement(new StreamRecord<>("second"));
            assertThatThrownBy(operator(h)::waitInFlightEventsFinished)
                    .hasStackTraceContaining("second input");
            List<TraceRecord> attempts = runs();
            assertThat(attempts).hasSize(4);
            assertAttempt(attempts.subList(0, 2), "success");
            assertAttempt(attempts.subList(2, 4), "failed");
            assertNoActiveRun(operator(h));
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsSucceeded").getCount())
                    .isOne();
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsFailed").getCount()).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keySelectionFailureDoesNotAdmitAnInput(boolean parallel) throws Exception {
        try (var h =
                new KeyedOneInputStreamOperatorTestHarness<Long, String, Object>(
                        new ActionExecutionOperatorFactory<>(plan(parallel, false), true),
                        value -> {
                            throw new LinkageError("key selection");
                        },
                        Types.LONG)) {
            h.open();
            assertThatThrownBy(() -> h.processElement(new StreamRecord<>("input")))
                    .hasStackTraceContaining("key selection");
            assertThat(runs()).isEmpty();
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsFailed").getCount()).isZero();
            assertNoActiveRun(operator(h));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void enqueueFailureLeavesTheActiveRunAndItsWatermarkAlone(boolean parallel) throws Exception {
        try (var h = harness(plan(parallel, false))) {
            h.open();
            h.processElement(new StreamRecord<>("wait"));
            CurrentRunTimerTest.pumpUntil(h, () -> h.numProcessingTimeTimers() == 1);
            h.processWatermark(new Watermark(5));
            var op = operator(h);
            var state = op.getOperatorStateManager();
            Field field = OperatorStateManager.class.getDeclaredField("pendingInputEventsKState");
            field.setAccessible(true);
            Object original = field.get(state);
            ListState<Event> queue = mock(ListState.class);
            doThrow(new IOException("queue full")).when(queue).add(any());
            field.set(state, queue);
            assertThatThrownBy(() -> h.processElement(new StreamRecord<>("second")))
                    .hasMessage("queue full");
            field.set(state, original);

            assertThat(runs()).extracting(TraceRecord::getStatus).containsExactly("started");
            assertThat(op).extracting("inFlightInputRecords").isEqualTo(1);
            var group = metrics(op);
            assertThat(group.getCounter("numOfInputRunsFailed").getCount()).isOne();
            assertThat(group.getGauge("numOfActiveInputRuns").getValue()).isEqualTo(1L);
            assertThat(group.getGauge("numOfPendingInputEvents").getValue()).isEqualTo(0L);
            assertThat(group.getHistogram("inputRunLatencyMs").getCount()).isOne();
            assertThat(group.getHistogram("inputRunQueueLatencyMs").getCount()).isOne();
            assertThat(group.getHistogram("inputRunProcessingLatencyMs").getCount()).isZero();
            assertThat(op.getEventRouter().pollEligibleWatermark()).isNull();

            h.setProcessingTime(10);
            op.waitInFlightEventsFinished();
            assertAttempt(runs(), "success");
            assertThat(h.getOutput()).contains(new Watermark(5));
            assertNoActiveRun(op);
        }
    }

    private enum BrokenKey {
        INSTANCE;

        @Override
        public String toString() {
            throw new LinkageError("key decoding");
        }
    }

    @Test
    void keyResolutionFailureHasRunIdentityWithoutBusinessKey() throws Exception {
        try (var h =
                new KeyedOneInputStreamOperatorTestHarness<BrokenKey, String, Object>(
                        new ActionExecutionOperatorFactory<>(plan(false, false), true),
                        value -> BrokenKey.INSTANCE,
                        TypeInformation.of(BrokenKey.class))) {
            h.open();
            assertThatThrownBy(() -> h.processElement(new StreamRecord<>("input")))
                    .isInstanceOf(LinkageError.class)
                    .hasMessage("key decoding");
            TraceRecord failed = assertAttempt(runs(), "failed");
            assertThat(failed.getContext().getBusinessKey()).isNull();
            assertNoActiveRun(operator(h));
            assertThat(failed.getContext().getEntityMetadata())
                    .containsEntry("abortScope", "framework")
                    .containsEntry("rootEventType", InputEvent.EVENT_TYPE);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void independentTimersHaveTheirOwnRunEvenWithoutInputEvents(boolean parallel) throws Exception {
        try (var h = harness(plan(parallel, false))) {
            h.open();
            h.processElement(new StreamRecord<>("timers"));
            operator(h).waitInFlightEventsFinished();
            h.setProcessingTime(10);
            operator(h).waitInFlightEventsFinished();
            h.processWatermark(new Watermark(20));
            operator(h).waitInFlightEventsFinished();
            assertThat(h.extractOutputValues()).containsExactly("tick", "tick");
            List<TraceRecord> attempts = runs();
            assertThat(attempts).hasSize(6);
            assertThat(attempts)
                    .filteredOn(r -> "started".equals(r.getStatus()))
                    .extracting(r -> r.getContext().getInputRunId())
                    .doesNotHaveDuplicates();
            for (int i : List.of(2, 4)) {
                TraceRecord terminal = assertAttempt(attempts.subList(i, i + 2), "success");
                assertThat(terminal.getContext().getEntityMetadata())
                        .containsEntry("triggerType", "timer")
                        .containsEntry("rootEventType", "tick")
                        .containsEntry("outputEventCount", 1L);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void onlyWaitingTimersRetainTheirRunAcrossRecovery(boolean parallel, boolean rocks)
            throws Exception {
        OperatorSubtaskState snapshot;
        RunTraceState queuedTimer;
        try (var h = harness(plan(parallel, false))) {
            h.setStateBackend(
                    rocks ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
            h.open();
            h.processElement(new StreamRecord<>("queuedTimer"));
            CurrentRunTimerTest.pumpUntil(h, () -> h.numProcessingTimeTimers() == 2);
            h.setProcessingTime(10);
            assertThat(runs()).extracting(TraceRecord::getStatus).containsExactly("started");
            queuedTimer =
                    StreamSupport.stream(
                                    operator(h)
                                            .getOperatorStateManager()
                                            .getRunTraceState()
                                            .values()
                                            .spliterator(),
                                    false)
                            .filter(state -> "timer".equals(state.triggerType))
                            .findFirst()
                            .orElseThrow();
            assertThat(queuedTimer.originalReceivedAt).isNotBlank();
            assertThat(queuedTimer.originalStartedAt).isNull();
            snapshot = h.snapshot(1L, 10L);
        }
        assertThat(runs()).hasSize(1);
        TraceRecord original = runs().get(0);
        RecordingTraceLogger.reset();
        try (var h = harness(plan(parallel, false))) {
            h.setStateBackend(
                    rocks ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
            h.initializeState(snapshot);
            h.open();
            CurrentRunTimerTest.pumpUntil(h, () -> h.getTaskMailbox().size() == 0);
            assertThat(runs()).extracting(TraceRecord::getStatus).containsExactly("started");
            h.setProcessingTime(20);
            operator(h).waitInFlightEventsFinished();
            List<TraceRecord> attempts = runs();
            assertThat(attempts).hasSize(4);
            TraceRecord terminal = assertAttempt(attempts.subList(0, 2), "success");
            assertThat(terminal.getContext().getInputRunId())
                    .isEqualTo(original.getContext().getInputRunId());
            assertThat(terminal.getContext().getExecutionId())
                    .isNotEqualTo(original.getContext().getExecutionId());
            assertThat(terminal.getContext().getEntityMetadata())
                    .containsEntry("recovered", true)
                    .containsEntry("originalStartedAt", original.getTimestamp())
                    .containsEntry("previousExecutionId", original.getContext().getExecutionId())
                    .containsEntry(
                            "rootEventId",
                            original.getContext().getEntityMetadata().get("rootEventId"))
                    .containsEntry("actionExecutionCount", 1L)
                    .containsEntry("outputEventCount", 1L)
                    .doesNotContainKey("queueDurationMs");
            TraceRecord queued = assertAttempt(attempts.subList(2, 4), "success");
            assertThat(queued.getContext().getInputRunId()).isEqualTo(queuedTimer.inputRunId);
            assertThat(operator(h).getOperatorStateManager().getRunTraceState().isEmpty()).isTrue();
            assertThat(queued.getContext().getEntityMetadata())
                    .containsEntry("originalReceivedAt", queuedTimer.originalReceivedAt)
                    .containsEntry("rootEventType", InputEvent.EVENT_TYPE)
                    .containsEntry("triggerType", "timer")
                    .doesNotContainKeys("recovered", "queueDurationMs");
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsSucceeded").getCount())
                    .isOne();
            assertThat(metrics(operator(h)).getHistogram("inputRunProcessingLatencyMs").getCount())
                    .isOne();
            assertThat(metrics(operator(h)).getHistogram("inputRunLatencyMs").getCount()).isZero();
        }
    }

    @Test
    void independentTimerDecodeFailureDoesNotAbortTheWaitingRun() throws Exception {
        try (var h = harness(plan(false, false))) {
            h.open();
            h.processElement(new StreamRecord<>("queuedTimer"));
            CurrentRunTimerTest.pumpUntil(h, () -> h.numProcessingTimeTimers() == 2);
            operator(h)
                    .getOperatorStateManager()
                    .getTimerRegistrations()
                    .put(
                            "timer",
                            new TimerOperation(
                                    "timer",
                                    10,
                                    false,
                                    new byte[] {1},
                                    TimerMode.TRIGGER_AFTER_CURRENT_RUN));
            assertThatThrownBy(() -> h.setProcessingTime(10)).isInstanceOf(Exception.class);
            assertThat(runs()).extracting(TraceRecord::getStatus).containsExactly("started");
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsFailed").getCount()).isZero();
        }
    }

    @Test
    void timerCallbackFailureTerminatesTheOwner() throws Exception {
        try (var h = harness(plan(false, false))) {
            h.open();
            h.processElement(new StreamRecord<>("wait"));
            CurrentRunTimerTest.pumpUntil(h, () -> h.numProcessingTimeTimers() == 1);
            operator(h)
                    .getOperatorStateManager()
                    .getTimerRegistrations()
                    .put(
                            "wait",
                            new TimerOperation(
                                    "wait",
                                    10,
                                    false,
                                    new byte[] {1},
                                    TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER));
            assertThatThrownBy(() -> h.setProcessingTime(10)).isInstanceOf(Exception.class);
            TraceRecord failed = assertAttempt(runs(), "failed");
            assertThat(failed.getContext().getEntityMetadata())
                    .containsEntry("abortScope", "framework")
                    .containsEntry("actionExecutionCount", 1L);
        }
    }

    @Test
    void restoredWorkerNoopTaskDoesNotBecomeVisibleActionOnSequentialEngine() throws Exception {
        OperatorSubtaskState snapshot;
        AgentConfiguration parallelConfig = new AgentConfiguration();
        parallelConfig.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, true);
        parallelConfig.set(AgentConfigOptions.TRACE_LOG_TARGETS, List.of(TraceLogTarget.all()));
        try (var mocked = mockStatic(ContinuationActionExecutor.class)) {
            mocked.when(ContinuationActionExecutor::isContinuationSupported).thenReturn(false);
            try (var h = harness(new AgentPlan(Map.of(), Map.of(), parallelConfig, "orders"))) {
                h.open();
                h.processElement(new StreamRecord<>("no matches"));
                snapshot = h.snapshot(1L, 10L);
            }
        }
        RecordingTraceLogger.reset();
        AgentConfiguration sequentialConfig = new AgentConfiguration();
        sequentialConfig.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        sequentialConfig.set(AgentConfigOptions.TRACE_LOG_TARGETS, List.of(TraceLogTarget.all()));
        try (var h = harness(new AgentPlan(Map.of(), Map.of(), sequentialConfig, "orders"))) {
            h.initializeState(snapshot);
            h.open();
            CurrentRunTimerTest.pumpUntil(h, () -> h.getTaskMailbox().size() == 0);
            TraceRecord terminal = assertAttempt(runs(), "success");
            assertThat(terminal.getContext().getEntityMetadata())
                    .containsEntry("recovered", true)
                    .containsEntry("actionExecutionCount", 0L);
            assertThat(RecordingTraceLogger.records())
                    .noneMatch(r -> "action".equals(r.getContext().getEntityType()));
            assertThat(metrics(operator(h)).getCounter("numOfActionsExecuted").getCount()).isZero();
        }
    }

    public static void sharedWork(Event event, RunnerContext ctx) throws Exception {
        String input = String.valueOf(InputEvent.fromEvent(event).getInput());
        if ("delegate".equals(input)) {
            SubagentSetup child = (SubagentSetup) ctx.getResource("child", ResourceType.AGENT);
            SubagentResult result = child.submit(ctx, "leaf").await();
            ctx.sendEvent(new OutputEvent(((List<?>) result.getResult()).get(0)));
        } else {
            ctx.sendEvent(new OutputEvent("child:" + input));
        }
    }

    @Test
    void subgraphChildActionsPairQueueAndSchedulingMetrics() throws Exception {
        Agent child = new Agent();
        child.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                AgentRunTraceTest.class.getMethod("sharedWork", Event.class, RunnerContext.class));
        Agent parent = new Agent();
        parent.addResource("child", ResourceType.AGENT, child);
        parent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                AgentRunTraceTest.class.getMethod("sharedWork", Event.class, RunnerContext.class));
        AgentPlan plan = new AgentPlan(parent);
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, true);
        plan.getConfig().set(AgentExecutionOptions.NUM_ASYNC_THREADS, 4);
        try (var h = harness(plan)) {
            h.open();
            h.processElement(new StreamRecord<>("delegate"));
            operator(h).waitInFlightEventsFinished();
            assertThat(h.extractOutputValues()).containsExactly("child:leaf");
            FlinkAgentsMetricGroupImpl actionMetrics =
                    metrics(operator(h)).getSubGroup("action", "sharedWork");
            assertThat(actionMetrics.getHistogram("actionSchedulingLatencyMs").getCount())
                    .isEqualTo(2L);
            assertThat((Long) actionMetrics.getGauge("numOfPendingActionTasks").getValue())
                    .isZero();
            assertThat((Long) actionMetrics.getGauge("numOfActiveActionExecutions").getValue())
                    .isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedCallsAccumulateAcrossTimerTurnsWhileDeduplicatingPerAction(boolean parallel)
            throws Exception {
        try (var h = harness(plan(parallel, false))) {
            h.open();
            h.processElement(new StreamRecord<>("pollRetry"));
            CurrentRunTimerTest.pumpUntil(h, () -> h.numProcessingTimeTimers() == 1);
            h.setProcessingTime(10);
            operator(h).waitInFlightEventsFinished();
            assertThat(h.extractOutputValues()).containsExactly("polled");
            TraceRecord terminal = assertAttempt(runs(), "success");
            assertThat(terminal.getContext().getEntityMetadata())
                    .containsEntry("actionExecutionCount", 2L)
                    .containsEntry("failedExecutionCount", 3L)
                    .containsEntry("outputEventCount", 1L);
        }
    }
}
