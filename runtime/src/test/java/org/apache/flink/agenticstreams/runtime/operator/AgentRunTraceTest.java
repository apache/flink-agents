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
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions.ConditionEvaluationFailureStrategy;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.context.TimerMode;
import org.apache.flink.agenticstreams.api.logger.LoggerType;
import org.apache.flink.agenticstreams.api.logger.TraceLogOptions;
import org.apache.flink.agenticstreams.api.logger.TraceLogTarget;
import org.apache.flink.agenticstreams.api.logger.TraceLoggerFactory;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporters;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.operator.ActionExecutionOperatorTest.RecordingTraceLogger;
import org.apache.flink.agenticstreams.runtime.tracelog.Slf4jTraceLogger;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.streaming.api.watermark.Watermark;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        String rawInput = (String) InputEvent.fromEvent(event).getInput();
        String input =
                rawInput.contains(":") ? rawInput.substring(rawInput.indexOf(':') + 1) : rawInput;
        switch (input) {
            case "soft":
                ExecutionReporters.failed(
                        ctx, "call", "custom", "lookup", new Exception("rejected"), "invalid");
                ctx.sendEvent(new OutputEvent("one"));
                ctx.sendEvent(new OutputEvent("two"));
                break;
            case "hard":
                throw new LinkageError("fatal");
            case "waitConditionFail":
                ctx.registerTimerAt(
                        "wait",
                        Instant.ofEpochMilli(10),
                        new Event("condTick"),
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
            case "writeStm":
                ctx.getShortTermMemory().set("user.tier", "gold");
                break;
            case "writeStmAndWait":
                ctx.getShortTermMemory().set("user.tier", "gold");
                ctx.registerTimerAt(
                        "wait",
                        Instant.ofEpochMilli(20),
                        new Event("tick"),
                        TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER);
                break;
            default:
                ctx.sendEvent(new OutputEvent(input));
        }
    }

    private static AgentPlan plan(boolean parallel, boolean all) throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        config.set(
                AgentExecutionOptions.CONDITION_EVALUATION_FAILURE_STRATEGY,
                ConditionEvaluationFailureStrategy.FAIL);
        if (all) {
            config.set(TraceLogOptions.TARGETS, List.of(TraceLogTarget.all()));
        }
        Action action =
                new Action(
                        "work",
                        new JavaFunction(
                                AgentRunTraceTest.class,
                                "work",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        List.of(
                                InputEvent.EVENT_TYPE,
                                "tick",
                                "type == 'condTick' && attributes.missing > 0"));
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
    void defaultTargetsRecordEventsAndAgentRunAttempts(boolean parallel) throws Exception {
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
                    .containsEntry("rootEventType", InputEvent.EVENT_TYPE)
                    .containsEntry(
                            "rootEventId",
                            RecordingTraceLogger.records()
                                    .get(1)
                                    .getContext()
                                    .getEntityMetadata()
                                    .get("eventId"))
                    .doesNotContainKey("recovered");
            assertThat(second.getContext().getInputRunId())
                    .isNotEqualTo(first.getContext().getInputRunId());
            operator(h).setCurrentKey(0L);
            assertThat(operator(h).getOperatorStateManager().getAgentRunTrace()).isNull();
            FlinkAgentsMetricGroupImpl metrics = metrics(operator(h));
            assertThat(metrics.getCounter("numOfInputRunsSucceeded").getCount()).isEqualTo(2L);
            assertThat(metrics.getCounter("numOfInputRunsFailed").getCount()).isZero();
            assertThat(metrics.getCounter("numOfActionsExecuted").getCount()).isEqualTo(2L);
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
            assertThat(failed.getProblemCategory()).isNull();
            TraceRecord action =
                    RecordingTraceLogger.records().stream()
                            .filter(
                                    r ->
                                            "action".equals(r.getContext().getEntityType())
                                                    && "failed".equals(r.getStatus()))
                            .findFirst()
                            .orElseThrow();
            assertThat(action.getDurationMs()).isPositive();
            assertThat(action.getProblemCategory()).isEqualTo("action_execution_failed");
            assertThat(failed.getAttributes())
                    .containsEntry("errorType", LinkageError.class.getName())
                    .containsEntry("errorMessage", "fatal");
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsFailed").getCount()).isOne();
        }
    }

    @Test
    void preStartFailureFailsRunWithoutInventingAnActionExecution() throws Exception {
        try (var h = harness(plan(true, true))) {
            h.open();
            operator(h)
                    .addTaskLifecycleListener(
                            new TaskLifecycleListener() {
                                @Override
                                public void onActionPrepared(ActionTask task) {
                                    throw new IllegalStateException("prepare failed");
                                }
                            });
            h.processElement(new StreamRecord<>("drop"));
            assertThatThrownBy(operator(h)::waitInFlightEventsFinished)
                    .rootCause()
                    .hasMessage("prepare failed");
            assertThat(RecordingTraceLogger.records())
                    .noneMatch(r -> "action".equals(r.getContext().getEntityType()));
            assertAttempt(runs(), "failed");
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
                        .containsEntry("rootEventType", "tick");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyWaitingTimersRetainTheirRunAcrossRecovery(boolean parallel) throws Exception {
        OperatorSubtaskState snapshot;
        try (var h = harness(plan(parallel, false))) {
            h.open();
            h.processElement(new StreamRecord<>("queuedTimer"));
            CurrentRunTimerTest.pumpUntil(h, () -> h.numProcessingTimeTimers() == 2);
            h.setProcessingTime(10);
            assertThat(runs()).extracting(TraceRecord::getStatus).containsExactly("started");
            snapshot = h.snapshot(1L, 10L);
        }
        TraceRecord original = runs().get(0);
        RecordingTraceLogger.reset();
        try (var h = harness(plan(parallel, false))) {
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
                            original.getContext().getEntityMetadata().get("rootEventId"));
            TraceRecord queued = assertAttempt(attempts.subList(2, 4), "success");
            assertThat(queued.getContext().getInputRunId())
                    .isNotEqualTo(original.getContext().getInputRunId());
            operator(h).setCurrentKey(0L);
            assertThat(operator(h).getOperatorStateManager().getAgentRunTrace()).isNull();
            assertThat(queued.getContext().getEntityMetadata())
                    .containsEntry("rootEventType", InputEvent.EVENT_TYPE)
                    .doesNotContainKey("recovered");
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsSucceeded").getCount())
                    .isOne();
            assertThat(metrics(operator(h)).getHistogram("inputRunProcessingLatencyMs").getCount())
                    .isOne();
            assertThat(metrics(operator(h)).getHistogram("inputRunLatencyMs").getCount()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void waitingTimerFailureTerminatesTheOwner(boolean parallel) throws Exception {
        try (var h = harness(plan(parallel, false))) {
            h.open();
            h.processElement(new StreamRecord<>("waitConditionFail"));
            CurrentRunTimerTest.pumpUntil(h, () -> h.numProcessingTimeTimers() == 1);
            assertThat(metrics(operator(h)).getGauge("numOfActiveInputRuns").getValue())
                    .isEqualTo(1L);
            assertThatThrownBy(
                            () -> {
                                h.setProcessingTime(10);
                                operator(h).waitInFlightEventsFinished();
                            })
                    .rootCause()
                    .hasMessageContaining("key 'missing' is not present");
            TraceRecord failed = assertAttempt(runs(), "failed");
            assertThat(failed.getProblemCategory()).isNull();
            assertThat(metrics(operator(h)).getCounter("numOfInputRunsFailed").getCount()).isOne();
            assertThat(metrics(operator(h)).getGauge("numOfActiveInputRuns").getValue())
                    .isEqualTo(0L);
        }
    }

    @Test
    void shortTermMemorySnapshotIsOptInIsolatedPerKeyAndIncludedOnRecovery() throws Exception {
        // Default disabled: agent_run(started) has no shortTermMemory attribute.
        try (var h = harness(plan(false, false))) {
            h.open();
            h.processElement(new StreamRecord<>("writeStm"));
            operator(h).waitInFlightEventsFinished();
            assertThat(runs().get(0).getAttributes()).doesNotContainKey("shortTermMemory");
        }

        // Enabled + agent_run selected: captures per-key STM before actions and on recovery.
        RecordingTraceLogger.reset();
        AgentPlan enabledPlan = plan(false, false);
        enabledPlan.getConfig().set(ShortTermMemoryOptions.SNAPSHOT_ON_RUN_START, true);
        OperatorSubtaskState snapshot;
        try (var h =
                new KeyedOneInputStreamOperatorTestHarness<String, String, Object>(
                        new ActionExecutionOperatorFactory<>(enabledPlan, true),
                        value -> value.substring(0, 2),
                        Types.STRING)) {
            h.open();
            h.processElement(new StreamRecord<>("k1:writeStm"));
            operator(h).waitInFlightEventsFinished();
            h.processElement(new StreamRecord<>("k2:writeStm"));
            operator(h).waitInFlightEventsFinished();
            h.processElement(new StreamRecord<>("k1:writeStmAndWait"));
            CurrentRunTimerTest.pumpUntil(h, () -> h.numProcessingTimeTimers() == 1);

            List<TraceRecord> starts =
                    runs().stream()
                            .filter(r -> TraceRecord.Statuses.STARTED.equals(r.getStatus()))
                            .collect(Collectors.toList());
            assertThat(starts).hasSize(3);
            assertThat(starts.get(0).getAttributes()).containsEntry("shortTermMemory", Map.of());
            assertThat(starts.get(1).getAttributes()).containsEntry("shortTermMemory", Map.of());
            assertThat(starts.get(2).getAttributes())
                    .containsEntry("shortTermMemory", Map.of("user.tier", "gold"));
            snapshot = h.snapshot(1L, 10L);
        }

        RecordingTraceLogger.reset();
        try (var h =
                new KeyedOneInputStreamOperatorTestHarness<String, String, Object>(
                        new ActionExecutionOperatorFactory<>(enabledPlan, true),
                        value -> value.substring(0, 2),
                        Types.STRING)) {
            h.initializeState(snapshot);
            h.open();
            CurrentRunTimerTest.pumpUntil(h, () -> h.getTaskMailbox().size() == 0);
            assertThat(runs())
                    .singleElement()
                    .satisfies(
                            rec -> {
                                assertThat(rec.getStatus()).isEqualTo(TraceRecord.Statuses.STARTED);
                                assertThat(rec.getContext().getEntityMetadata())
                                        .containsEntry("recovered", true);
                                assertThat(rec.getAttributes())
                                        .containsEntry(
                                                "shortTermMemory", Map.of("user.tier", "gold"));
                            });
        }

        // Enabled + agent_run selected: the run-start scan refreshes ON_READ_AND_WRITE TTL.
        RecordingTraceLogger.reset();
        AgentPlan ttlSelectedPlan = plan(false, false);
        ttlSelectedPlan.getConfig().set(ShortTermMemoryOptions.SNAPSHOT_ON_RUN_START, true);
        ttlSelectedPlan
                .getConfig()
                .set(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL, Duration.ofMillis(100));
        ttlSelectedPlan
                .getConfig()
                .set(TraceLogOptions.TARGETS, List.of(TraceLogTarget.agentRuns()));
        try (var h = harness(ttlSelectedPlan)) {
            h.open();
            h.setStateTtlProcessingTime(0);
            h.processElement(new StreamRecord<>("writeStm"));
            operator(h).waitInFlightEventsFinished();
            h.setStateTtlProcessingTime(60);
            h.processElement(new StreamRecord<>("drop"));
            operator(h).waitInFlightEventsFinished();
            h.setStateTtlProcessingTime(120);
            operator(h).setCurrentKey(0L);
            assertThat(
                            operator(h)
                                    .getOperatorStateManager()
                                    .getShortTermMemState()
                                    .get("user.tier"))
                    .isNotNull();
        }

        // Enabled + agent_run excluded from trace-log.targets: neither emits agent_run nor scans
        // STM (so ON_READ_AND_WRITE TTL is not refreshed at 60 ms and expires by 120 ms).
        RecordingTraceLogger.reset();
        AgentPlan eventOnlyPlan = plan(false, false);
        eventOnlyPlan.getConfig().set(ShortTermMemoryOptions.SNAPSHOT_ON_RUN_START, true);
        eventOnlyPlan
                .getConfig()
                .set(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL, Duration.ofMillis(100));
        eventOnlyPlan.getConfig().set(TraceLogOptions.TARGETS, List.of(TraceLogTarget.events()));
        try (var h = harness(eventOnlyPlan)) {
            h.open();
            h.setStateTtlProcessingTime(0);
            h.processElement(new StreamRecord<>("writeStm"));
            operator(h).waitInFlightEventsFinished();
            h.setStateTtlProcessingTime(60);
            h.processElement(new StreamRecord<>("drop"));
            operator(h).waitInFlightEventsFinished();
            h.setStateTtlProcessingTime(120);
            operator(h).setCurrentKey(0L);
            assertThat(
                            operator(h)
                                    .getOperatorStateManager()
                                    .getShortTermMemState()
                                    .get("user.tier"))
                    .isNull();
            assertThat(runs()).isEmpty();
        }
    }
}
