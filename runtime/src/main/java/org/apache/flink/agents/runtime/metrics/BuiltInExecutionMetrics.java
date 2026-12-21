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
import org.apache.flink.agents.runtime.lifecycle.ComponentExecutionListener;

import java.util.Map;
import java.util.function.Predicate;

/** Derives built-in LLM, tool, and sub-agent metrics from {@link TraceRecord} observations. */
final class BuiltInExecutionMetrics {

    private final FlinkAgentsMetricGroupImpl agentMetricGroup;
    private final Map<String, ExecutionMetricRecorder> metricRecordersByEntityType;

    BuiltInExecutionMetrics(
            FlinkAgentsMetricGroupImpl agentMetricGroup, Predicate<String> isRegisteredTool) {
        this.agentMetricGroup = agentMetricGroup;
        this.metricRecordersByEntityType = createRecorders(isRegisteredTool);
    }

    private static Map<String, ExecutionMetricRecorder> createRecorders(
            Predicate<String> isRegisteredTool) {
        ExecutionMetricRecorder llmMetricRecorder = new LlmExecutionMetricRecorder();
        ExecutionMetricRecorder toolMetricRecorder =
                new ToolExecutionMetricRecorder(isRegisteredTool);
        ExecutionMetricRecorder subagentMetricRecorder = new SubagentExecutionMetricRecorder();
        return Map.of(
                llmMetricRecorder.entityType(),
                llmMetricRecorder,
                toolMetricRecorder.entityType(),
                toolMetricRecorder,
                subagentMetricRecorder.entityType(),
                subagentMetricRecorder);
    }

    void executionRecordObserved(String actionName, TraceRecord record) {
        executionRecordObserved(actionName, record, metricRecordersByEntityType);
    }

    ComponentExecutionListener createListener(
            String actionName, Predicate<String> isRegisteredTool) {
        Map<String, ExecutionMetricRecorder> recorders = createRecorders(isRegisteredTool);
        return record -> executionRecordObserved(actionName, record, recorders);
    }

    private void executionRecordObserved(
            String actionName, TraceRecord record, Map<String, ExecutionMetricRecorder> recorders) {
        TraceContext traceContext = record.getContext();
        ExecutionMetricRecorder recorder = recorders.get(traceContext.getEntityType());
        if (isBlank(actionName) || recorder == null) {
            return;
        }

        boolean succeeded = TraceRecord.Statuses.SUCCESS.equals(record.getStatus());
        boolean failed = TraceRecord.Statuses.FAILED.equals(record.getStatus());
        if (!succeeded && !failed) {
            return;
        }

        Long latencyMs = record.getDurationMs() == null ? null : record.getDurationMs().longValue();

        FlinkAgentsMetricGroupImpl actionMetricGroup =
                agentMetricGroup.getSubGroup("action", actionName);
        ExecutionMetricRecorder.Outcome outcome =
                succeeded
                        ? ExecutionMetricRecorder.Outcome.SUCCEEDED
                        : ExecutionMetricRecorder.Outcome.FAILED;
        recorder.record(actionMetricGroup, traceContext, outcome, latencyMs);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
