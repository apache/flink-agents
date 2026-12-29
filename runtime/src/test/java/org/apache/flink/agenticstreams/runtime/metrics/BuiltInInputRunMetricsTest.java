/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.flink.agenticstreams.runtime.metrics;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecords;
import org.apache.flink.metrics.Counter;
import org.apache.flink.metrics.Histogram;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

class BuiltInInputRunMetricsTest {

    private final AtomicLong nanoTime = new AtomicLong();

    private FlinkAgentsMetricGroupImpl metricGroup;
    private BuiltInInputRunMetrics metrics;

    @BeforeEach
    void setUp() {
        metricGroup =
                new FlinkAgentsMetricGroupImpl(
                        UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup());
        metrics = new BuiltInInputRunMetrics(metricGroup, nanoTime::get);
    }

    @Test
    void completedRunIsSuccessfulAndLatencyIncludesQueueTime() {
        setTimeMillis(100L);
        Event inputEvent = new InputEvent("input");
        TraceContext inputRun = agentRun(inputEvent, false);

        metrics.inputEventReceived(inputEvent);
        setTimeMillis(130L);
        startRun(inputRun);
        setTimeMillis(200L);
        succeedRun(inputRun, 70.0);

        assertThat(counter(BuiltInInputRunMetrics.NUM_INPUT_RUNS_SUCCEEDED).getCount())
                .isEqualTo(1L);
        assertThat(counter(BuiltInInputRunMetrics.NUM_INPUT_RUNS_FAILED).getCount()).isZero();
        assertHistogram(BuiltInInputRunMetrics.INPUT_RUN_LATENCY_MS, 1L, 100L);
        assertHistogram(BuiltInInputRunMetrics.INPUT_RUN_QUEUE_LATENCY_MS, 1L, 30L);
        assertHistogram(BuiltInInputRunMetrics.INPUT_RUN_PROCESSING_LATENCY_MS, 1L, 70L);
        assertThat(gauge(BuiltInInputRunMetrics.NUM_ACTIVE_INPUT_RUNS)).isZero();
    }

    @Test
    void inputProcessingFailureBeforeRunStartIsRecorded() {
        setTimeMillis(100L);
        Event inputEvent = new InputEvent("input");

        metrics.inputEventReceived(inputEvent);
        setTimeMillis(125L);
        metrics.inputEventFailed(inputEvent);

        assertThat(counter(BuiltInInputRunMetrics.NUM_INPUT_RUNS_FAILED).getCount()).isEqualTo(1L);
        assertHistogram(BuiltInInputRunMetrics.INPUT_RUN_LATENCY_MS, 1L, 25L);
        assertThat(histogram(BuiltInInputRunMetrics.INPUT_RUN_QUEUE_LATENCY_MS).getCount())
                .isZero();
        assertThat(histogram(BuiltInInputRunMetrics.INPUT_RUN_PROCESSING_LATENCY_MS).getCount())
                .isZero();
    }

    @Test
    void restoredRunRebuildsActiveGaugeWithoutRecordingHistoricalSamples() {
        TraceContext firstRun = agentRun(new InputEvent("first"), true);
        TraceContext secondRun = agentRun(new InputEvent("second"), true);

        startRun(firstRun);
        startRun(firstRun);
        startRun(secondRun);
        assertThat(gauge(BuiltInInputRunMetrics.NUM_ACTIVE_INPUT_RUNS)).isEqualTo(2L);

        succeedRun(firstRun, 75.0);
        succeedRun(firstRun, 75.0);
        assertThat(gauge(BuiltInInputRunMetrics.NUM_ACTIVE_INPUT_RUNS)).isEqualTo(1L);
        succeedRun(secondRun, 75.0);

        assertThat(counter(BuiltInInputRunMetrics.NUM_INPUT_RUNS_SUCCEEDED).getCount()).isZero();
        assertThat(counter(BuiltInInputRunMetrics.NUM_INPUT_RUNS_FAILED).getCount()).isZero();
        assertThat(histogram(BuiltInInputRunMetrics.INPUT_RUN_LATENCY_MS).getCount()).isZero();
        assertThat(histogram(BuiltInInputRunMetrics.INPUT_RUN_PROCESSING_LATENCY_MS).getCount())
                .isZero();
        assertThat(gauge(BuiltInInputRunMetrics.NUM_ACTIVE_INPUT_RUNS)).isZero();
    }

    @Test
    void restoredPendingInputRecordsLocallyObservedOutcomeAndProcessingLatency() {
        Event inputEvent = new InputEvent("restored-pending");
        TraceContext inputRun = agentRun(inputEvent, false);

        metrics.restorePendingInputEvents(1L);
        metrics.pendingInputEventDequeued();
        setTimeMillis(300L);
        startRun(inputRun);
        setTimeMillis(375L);
        succeedRun(inputRun, 75.0);

        assertThat(counter(BuiltInInputRunMetrics.NUM_INPUT_RUNS_SUCCEEDED).getCount())
                .isEqualTo(1L);
        assertThat(histogram(BuiltInInputRunMetrics.INPUT_RUN_LATENCY_MS).getCount()).isZero();
        assertThat(histogram(BuiltInInputRunMetrics.INPUT_RUN_QUEUE_LATENCY_MS).getCount())
                .isZero();
        assertHistogram(BuiltInInputRunMetrics.INPUT_RUN_PROCESSING_LATENCY_MS, 1L, 75L);
        assertThat(gauge(BuiltInInputRunMetrics.NUM_PENDING_INPUT_EVENTS)).isZero();
        assertThat(gauge(BuiltInInputRunMetrics.NUM_ACTIVE_INPUT_RUNS)).isZero();
    }

    @Test
    void terminalFailureAndDuplicateNotificationsKeepGaugeAndCountersExact() {
        setTimeMillis(100L);
        Event firstInput = new InputEvent("first");
        TraceContext firstRun = agentRun(firstInput, false);
        metrics.inputEventReceived(firstInput);
        startRun(firstRun);

        setTimeMillis(110L);
        Event secondInput = new InputEvent("second");
        TraceContext secondRun = agentRun(secondInput, false);
        metrics.inputEventReceived(secondInput);
        startRun(secondRun);
        assertThat(gauge(BuiltInInputRunMetrics.NUM_ACTIVE_INPUT_RUNS)).isEqualTo(2L);

        setTimeMillis(150L);
        succeedRun(firstRun, 50.0);
        succeedRun(firstRun, 50.0);
        setTimeMillis(180L);
        failRun(secondRun, 70.0);

        assertThat(counter(BuiltInInputRunMetrics.NUM_INPUT_RUNS_SUCCEEDED).getCount())
                .isEqualTo(1L);
        assertThat(counter(BuiltInInputRunMetrics.NUM_INPUT_RUNS_FAILED).getCount()).isEqualTo(1L);
        assertThat(histogram(BuiltInInputRunMetrics.INPUT_RUN_LATENCY_MS).getCount()).isEqualTo(2L);
        assertThat(gauge(BuiltInInputRunMetrics.NUM_ACTIVE_INPUT_RUNS)).isZero();
    }

    @Test
    void pendingInputGaugeTracksQueueAndRestore() {
        assertThat(gauge(BuiltInInputRunMetrics.NUM_PENDING_INPUT_EVENTS)).isZero();
        metrics.pendingInputEventEnqueued();
        metrics.pendingInputEventEnqueued();
        assertThat(gauge(BuiltInInputRunMetrics.NUM_PENDING_INPUT_EVENTS)).isEqualTo(2L);
        metrics.pendingInputEventDequeued();
        assertThat(gauge(BuiltInInputRunMetrics.NUM_PENDING_INPUT_EVENTS)).isEqualTo(1L);
        metrics.restorePendingInputEvents(3L);
        assertThat(gauge(BuiltInInputRunMetrics.NUM_PENDING_INPUT_EVENTS)).isEqualTo(3L);
    }

    private void startRun(TraceContext run) {
        metrics.executionRecordObserved(TraceRecords.started(run, "2026-01-01T00:00:00Z"));
    }

    private void succeedRun(TraceContext run, double durationMs) {
        metrics.executionRecordObserved(
                TraceRecords.succeeded(run, "2026-01-01T00:00:01Z", durationMs));
    }

    private void failRun(TraceContext run, double durationMs) {
        metrics.executionRecordObserved(
                TraceRecords.failed(
                        run,
                        "2026-01-01T00:00:02Z",
                        durationMs,
                        new RuntimeException("boom"),
                        null));
    }

    private static TraceContext agentRun(Event rootEvent, boolean recovered) {
        Map<String, Object> metadata =
                recovered
                        ? Map.of(
                                "rootEventId",
                                rootEvent.getId().toString(),
                                "rootEventType",
                                rootEvent.getType(),
                                "recovered",
                                true)
                        : Map.of(
                                "rootEventId",
                                rootEvent.getId().toString(),
                                "rootEventType",
                                rootEvent.getType());
        return TraceContext.forAgentRun(
                UUID.randomUUID().toString(),
                "key",
                "agent",
                UUID.randomUUID().toString(),
                metadata);
    }

    private Counter counter(String name) {
        return metricGroup.getCounter(name);
    }

    private Histogram histogram(String name) {
        return metricGroup.getHistogram(name);
    }

    private long gauge(String name) {
        return (Long) metricGroup.getGauge(name).getValue();
    }

    private void setTimeMillis(long millis) {
        nanoTime.set(MILLISECONDS.toNanos(millis));
    }

    private void assertHistogram(String name, long count, long max) {
        Histogram histogram = histogram(name);
        assertThat(histogram.getCount()).isEqualTo(count);
        assertThat(histogram.getStatistics().getMax()).isEqualTo(max);
    }
}
