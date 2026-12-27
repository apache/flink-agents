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

import org.apache.flink.agents.api.trace.TraceContext;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.apache.flink.agents.api.trace.TraceRecords;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class BuiltInActionMetricsTest {

    private final AtomicLong nanoTime = new AtomicLong();
    private FlinkAgentsMetricGroupImpl metricGroup;
    private BuiltInActionMetrics metrics;

    @BeforeEach
    void setUp() {
        metricGroup =
                new FlinkAgentsMetricGroupImpl(
                        UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup());
        metrics = new BuiltInActionMetrics(metricGroup, nanoTime::get);
    }

    @Test
    void initialTaskRecordsSchedulingLatencyAndPendingCount() {
        metrics.actionTaskEnqueued("execution", false);
        assertThat(gauge(BuiltInActionMetrics.NUM_PENDING_ACTION_TASKS)).isEqualTo(1L);

        nanoTime.set(25_000_000L);
        metrics.actionTaskDequeued("execution", false);

        assertThat(gauge(BuiltInActionMetrics.NUM_PENDING_ACTION_TASKS)).isZero();
        assertThat(
                        metricGroup
                                .getHistogram(BuiltInActionMetrics.ACTION_SCHEDULING_LATENCY_MS)
                                .getStatistics()
                                .getMax())
                .isEqualTo(25L);
    }

    @Test
    void actionLifecycleRecordsExecutionLatency() {
        TraceContext action = actionExecution();

        metrics.executionRecordObserved(TraceRecords.started(action));
        metrics.executionRecordObserved(
                new TraceRecord(
                        action,
                        "2026-01-01T00:00:01Z",
                        TraceRecord.Statuses.SUCCESS,
                        null,
                        35.125,
                        null));

        assertThat(
                        metricGroup
                                .getHistogram(BuiltInActionMetrics.ACTION_EXECUTION_LATENCY_MS)
                                .getStatistics()
                                .getMax())
                .isEqualTo(35L);
        assertThat(gauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)).isZero();
    }

    @Test
    void continuationCanBePendingWhileLogicalExecutionIsActive() {
        TraceContext action = actionExecution();
        String executionId = action.getExecutionId();

        metrics.executionRecordObserved(TraceRecords.started(action));
        metrics.actionTaskEnqueued(executionId, true);

        assertThat(gauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)).isEqualTo(1L);
        assertThat(gauge(BuiltInActionMetrics.NUM_PENDING_ACTION_TASKS)).isEqualTo(1L);

        metrics.actionTaskDequeued(executionId, true);
        metrics.executionRecordObserved(
                new TraceRecord(
                        action,
                        "2026-01-01T00:00:01Z",
                        TraceRecord.Statuses.SUCCESS,
                        null,
                        35.125,
                        null));

        assertThat(gauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)).isZero();
        assertThat(gauge(BuiltInActionMetrics.NUM_PENDING_ACTION_TASKS)).isZero();
        assertThat(
                        metricGroup
                                .getHistogram(BuiltInActionMetrics.ACTION_SCHEDULING_LATENCY_MS)
                                .getCount())
                .isZero();
    }

    @Test
    void restoredActionIsPendingUntilTheNewAttemptStarts() {
        TraceContext action = actionExecution().restartAction(true);

        metrics.restoreActionTask();
        assertThat(gauge(BuiltInActionMetrics.NUM_PENDING_ACTION_TASKS)).isEqualTo(1L);
        assertThat(gauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)).isZero();

        metrics.actionTaskDequeued(action.getExecutionId(), false);
        metrics.executionRecordObserved(TraceRecords.started(action));
        assertThat(gauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)).isEqualTo(1L);
        metrics.executionRecordObserved(
                new TraceRecord(
                        action,
                        "2026-01-01T00:00:01Z",
                        TraceRecord.Statuses.SUCCESS,
                        null,
                        35.125,
                        null));

        assertThat(gauge(BuiltInActionMetrics.NUM_PENDING_ACTION_TASKS)).isZero();
        assertThat(gauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)).isZero();
        assertThat(
                        metricGroup
                                .getHistogram(BuiltInActionMetrics.ACTION_EXECUTION_LATENCY_MS)
                                .getCount())
                .isZero();
    }

    @Test
    void reusingARestoredActionDoesNotChangeTheActiveCountOrLatency() {
        TraceContext action = actionExecution().restartAction(true);

        metrics.executionRecordObserved(TraceRecords.started(actionExecution()));
        metrics.restoreActionTask();
        assertThat(gauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)).isEqualTo(1L);
        metrics.actionTaskDequeued(action.getExecutionId(), false);
        metrics.executionRecordObserved(TraceRecords.reused(action));

        assertThat(gauge(BuiltInActionMetrics.NUM_PENDING_ACTION_TASKS)).isZero();
        assertThat(gauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)).isEqualTo(1L);
        assertThat(
                        metricGroup
                                .getHistogram(BuiltInActionMetrics.ACTION_EXECUTION_LATENCY_MS)
                                .getCount())
                .isZero();
    }

    private long gauge(String name) {
        return (Long) metricGroup.getGauge(name).getValue();
    }

    private static TraceContext actionExecution() {
        return TraceContext.forAction(
                TraceContext.forAgentRun("run-1", "key", "agent", "attempt-1", Map.of()),
                "action",
                "trigger-event");
    }
}
