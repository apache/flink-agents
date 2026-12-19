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
package org.apache.flink.agents.runtime.metrics;

import org.apache.flink.metrics.Counter;
import org.apache.flink.metrics.Histogram;

import javax.annotation.Nullable;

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

    BuiltInInputRunMetrics(FlinkAgentsMetricGroupImpl metricGroup) {
        this.succeededCounter = metricGroup.getCounter(NUM_INPUT_RUNS_SUCCEEDED);
        this.failedCounter = metricGroup.getCounter(NUM_INPUT_RUNS_FAILED);
        this.latencyHistogram = metricGroup.getHistogram(INPUT_RUN_LATENCY_MS);
        this.queueLatencyHistogram = metricGroup.getHistogram(INPUT_RUN_QUEUE_LATENCY_MS);
        this.processingLatencyHistogram = metricGroup.getHistogram(INPUT_RUN_PROCESSING_LATENCY_MS);
        this.pendingInputEvents = new CurrentCountGauge(metricGroup, NUM_PENDING_INPUT_EVENTS);
        this.activeInputRuns = new CurrentCountGauge(metricGroup, NUM_ACTIVE_INPUT_RUNS);
    }

    /** The input failed during admission, before it took ownership of the key. */
    void inputEventFailed(double latencyMs) {
        failedCounter.inc();
        latencyHistogram.update((long) latencyMs);
    }

    void inputRunStarted(@Nullable Double queueDurationMs) {
        activeInputRuns.increment();
        if (queueDurationMs != null) {
            queueLatencyHistogram.update(queueDurationMs.longValue());
        }
    }

    void inputRunFinished(
            boolean failed, @Nullable Double processingMs, @Nullable Double latencyMs) {
        activeInputRuns.decrement();
        if (processingMs == null) {
            // Runs active at the checkpoint rebuild gauges only.
            return;
        }
        (failed ? failedCounter : succeededCounter).inc();
        processingLatencyHistogram.update(processingMs.longValue());
        if (latencyMs != null) {
            latencyHistogram.update(latencyMs.longValue());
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
}
