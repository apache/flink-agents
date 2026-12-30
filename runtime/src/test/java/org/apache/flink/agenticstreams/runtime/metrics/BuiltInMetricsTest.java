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

import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.api.trace.TraceRecords;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.metrics.MetricGroup;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class BuiltInMetricsTest {

    @Test
    void eventRecordWithExecutionLikeAttributesDoesNotCountAsExecution() {
        FlinkAgentsMetricGroupImpl metricGroup =
                new FlinkAgentsMetricGroupImpl(
                        UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup());
        BuiltInMetrics metrics = new BuiltInMetrics(metricGroup, new AgentPlan(Map.of()));
        TraceContext event =
                TraceContext.forEvent(
                        TraceContext.forAgentRun("run-1", "key", "agent", "attempt-1", Map.of()),
                        "search",
                        "event-id",
                        null,
                        null);
        TraceRecord eventRecord =
                TraceRecord.create(
                        event,
                        null,
                        null,
                        Map.of("status", TraceRecord.Statuses.SUCCESS, "entityType", "tool"));

        metrics.markExecutionRecord(eventRecord);
        metrics.createComponentMetricListener("action", ignored -> true)
                .onExecutionReported(eventRecord);

        assertThat(
                        metricGroup
                                .getSubGroup("action", "action")
                                .getSubGroup("tool", "search")
                                .getCounter(ToolExecutionMetricRecorder.NUM_TOOL_CALLS_SUCCEEDED)
                                .getCount())
                .isZero();
    }

    @Test
    void restoredActionMissingFromCurrentPlanKeepsItsMetricLifecycle() {
        MetricGroup parentMetricGroup =
                UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup();
        FlinkAgentsMetricGroupImpl metricGroup = new FlinkAgentsMetricGroupImpl(parentMetricGroup);
        BuiltInMetrics metrics = new BuiltInMetrics(metricGroup, new AgentPlan(Map.of()));
        TraceContext restoredAction =
                TraceContext.forAction(
                                TraceContext.forAgentRun(
                                        "run-1", "key", "agent", "attempt-1", Map.of()),
                                "restored_action",
                                "trigger-event")
                        .restartAction(true, "attempt-2");

        metrics.restoreActionTask(restoredAction);
        metrics.markActionTaskDequeued(restoredAction, false);
        metrics.markExecutionRecord(TraceRecords.reused(restoredAction));

        FlinkAgentsMetricGroupImpl actionMetricGroup =
                metricGroup.getSubGroup("action", "restored_action");
        assertThat(
                        actionMetricGroup
                                .getGauge(BuiltInActionMetrics.NUM_PENDING_ACTION_TASKS)
                                .getValue())
                .isEqualTo(0L);
        assertThat(
                        actionMetricGroup
                                .getGauge(BuiltInActionMetrics.NUM_ACTIVE_ACTION_EXECUTIONS)
                                .getValue())
                .isEqualTo(0L);
        assertThat(actionMetricGroup.getCounter("numOfActionsExecuted").getCount()).isEqualTo(1L);
        assertThat(metricGroup.getCounter("numOfActionsExecuted").getCount()).isEqualTo(1L);
    }
}
