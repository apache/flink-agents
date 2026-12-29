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
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.metrics.Counter;
import org.apache.flink.metrics.Histogram;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Tracks input-run outcomes and latency on the operator mailbox thread.
 *
 * <p>A run is successful when it reaches the operator's run-completion boundary and failed when an
 * unhandled exception terminates it. Handled or recovered execution failures do not change the
 * final run outcome. End-to-end latency starts when the input enters the operator and is split into
 * queueing and processing latency at the input-run start boundary.
 *
 * <p>Tracking state is intentionally process-local because Flink metrics reset when the task
 * restarts. Latency and outcome samples for runs already in flight when a task is restored are
 * excluded because their original timestamps are unavailable. Current-count gauges are rebuilt from
 * operator state.
 */
final class BuiltInInputRunMetrics {

    static final String NUM_INPUT_RUNS_SUCCEEDED = "numOfInputRunsSucceeded";
    static final String NUM_INPUT_RUNS_FAILED = "numOfInputRunsFailed";
    static final String INPUT_RUN_LATENCY_MS = "inputRunLatencyMs";
    static final String INPUT_RUN_QUEUE_LATENCY_MS = "inputRunQueueLatencyMs";
    static final String INPUT_RUN_PROCESSING_LATENCY_MS = "inputRunProcessingLatencyMs";
    static final String NUM_PENDING_INPUT_EVENTS = "numOfPendingInputEvents";
    static final String NUM_ACTIVE_INPUT_RUNS = "numOfActiveInputRuns";

    private final Counter succeededCounter;
    private final Counter failedCounter;
    private final Histogram latencyHistogram;
    private final Histogram queueLatencyHistogram;
    private final Histogram processingLatencyHistogram;
    private final CurrentCountGauge pendingInputEvents;
    private final CurrentCountGauge activeInputRuns;
    private final LongSupplier nanoTime;

    private final Map<String, Long> receivedInputNanos = new HashMap<>();
    private final Map<String, Long> activeReceivedNanos = new HashMap<>();
    private final Set<String> activeInputRunIds = new HashSet<>();

    BuiltInInputRunMetrics(FlinkAgentsMetricGroupImpl metricGroup, LongSupplier nanoTime) {
        this.succeededCounter = metricGroup.getCounter(NUM_INPUT_RUNS_SUCCEEDED);
        this.failedCounter = metricGroup.getCounter(NUM_INPUT_RUNS_FAILED);
        this.latencyHistogram = metricGroup.getHistogram(INPUT_RUN_LATENCY_MS);
        this.queueLatencyHistogram = metricGroup.getHistogram(INPUT_RUN_QUEUE_LATENCY_MS);
        this.processingLatencyHistogram = metricGroup.getHistogram(INPUT_RUN_PROCESSING_LATENCY_MS);
        this.pendingInputEvents = new CurrentCountGauge(metricGroup, NUM_PENDING_INPUT_EVENTS);
        this.activeInputRuns = new CurrentCountGauge(metricGroup, NUM_ACTIVE_INPUT_RUNS);
        this.nanoTime = nanoTime;
    }

    void inputEventReceived(Event inputEvent) {
        receivedInputNanos.putIfAbsent(eventId(inputEvent), nanoTime.getAsLong());
    }

    void inputEventFailed(Event inputEvent) {
        String inputEventId = eventId(inputEvent);
        Long receivedNanos = receivedInputNanos.remove(inputEventId);
        if (receivedNanos != null) {
            recordTerminal(true, receivedNanos);
        }
    }

    void executionRecordObserved(TraceRecord record) {
        TraceContext context = record.getContext();
        String executionId = context.getExecutionId();
        if (executionId == null) {
            return;
        }
        String status = record.getStatus();
        if (TraceRecord.Statuses.STARTED.equals(status)) {
            if (!activeInputRunIds.add(executionId)) {
                return;
            }
            activeInputRuns.increment();
            if (!isRecovered(context)) {
                Object rootEventId = context.getEntityMetadata().get("rootEventId");
                Long receivedNanos =
                        rootEventId instanceof String
                                ? receivedInputNanos.remove(rootEventId)
                                : null;
                if (receivedNanos != null) {
                    queueLatencyHistogram.update(
                            elapsedMillis(receivedNanos, nanoTime.getAsLong()));
                    activeReceivedNanos.put(executionId, receivedNanos);
                }
            }
        } else if (TraceRecord.Statuses.SUCCESS.equals(status)
                || TraceRecord.Statuses.FAILED.equals(status)) {
            if (!activeInputRunIds.remove(executionId)) {
                return;
            }
            activeInputRuns.decrement();
            Long receivedNanos = activeReceivedNanos.remove(executionId);
            if (isRecovered(context)) {
                return;
            }
            recordOutcome(TraceRecord.Statuses.FAILED.equals(status));
            if (receivedNanos != null) {
                latencyHistogram.update(elapsedMillis(receivedNanos, nanoTime.getAsLong()));
            }
            if (record.getDurationMs() != null) {
                processingLatencyHistogram.update(record.getDurationMs().longValue());
            }
        }
    }

    void pendingInputEventEnqueued() {
        pendingInputEvents.increment();
    }

    void pendingInputEventDequeued() {
        pendingInputEvents.decrement();
    }

    void restorePendingInputEvents(long count) {
        pendingInputEvents.set(count);
    }

    private void recordTerminal(boolean failed, long startNanos) {
        recordOutcome(failed);
        latencyHistogram.update(elapsedMillis(startNanos, nanoTime.getAsLong()));
    }

    private void recordOutcome(boolean failed) {
        if (failed) {
            failedCounter.inc();
        } else {
            succeededCounter.inc();
        }
    }

    private static boolean isRecovered(TraceContext context) {
        return Boolean.TRUE.equals(context.getEntityMetadata().get("recovered"));
    }

    private static String eventId(Event event) {
        return event.getId().toString();
    }

    private static long elapsedMillis(long startNanos, long endNanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, endNanos - startNanos));
    }
}
