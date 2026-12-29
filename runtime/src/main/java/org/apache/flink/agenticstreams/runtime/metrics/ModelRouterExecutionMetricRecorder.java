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

import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.api.trace.ModelRouterExecutionMetadataKeys;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.metrics.Histogram;

import java.util.Map;
import java.util.Set;

/**
 * Records framework-observed model routing decision latency and escalation metrics by router
 * resource.
 */
final class ModelRouterExecutionMetricRecorder implements ExecutionMetricRecorder {

    static final String ROUTING_DECISION_LATENCY_MS = "routingDecisionLatencyMs";
    static final String ROUTING_ESCALATION_COUNT = "routingEscalationCount";
    static final String ROUTING_ESCALATED_TOKENS = "routingEscalatedTokens";

    private static final Set<String> INITIAL_DECISION_SOURCES =
            Set.of(
                    ModelRouterExecutionMetadataKeys.SOURCE_STRATEGY,
                    ModelRouterExecutionMetadataKeys.SOURCE_LLM_JUDGE,
                    ModelRouterExecutionMetadataKeys.SOURCE_DECISION_MODEL,
                    ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);

    @Override
    public String entityType() {
        return ExecutionReporter.EntityTypes.MODEL_ROUTER;
    }

    @Override
    public void record(
            FlinkAgentsMetricGroupImpl actionMetricGroup,
            TraceContext traceContext,
            Outcome outcome,
            Long latencyMs) {
        if (outcome != Outcome.SUCCEEDED) {
            return;
        }
        String entityName = traceContext.getEntityName();
        if (entityName == null || entityName.isBlank()) {
            return;
        }
        Map<String, Object> metadata = traceContext.getEntityMetadata();
        Object rawSource = metadata.get(ModelRouterExecutionMetadataKeys.DECISION_SOURCE);
        if (!(rawSource instanceof String)) {
            return;
        }
        String decisionSource = (String) rawSource;
        if (INITIAL_DECISION_SOURCES.contains(decisionSource)) {
            FlinkAgentsMetricGroupImpl routerMetricGroup =
                    actionMetricGroup.getSubGroup("model_router", entityName);
            Histogram latencyHistogram =
                    routerMetricGroup.getHistogram(ROUTING_DECISION_LATENCY_MS);
            if (latencyMs != null) {
                latencyHistogram.update(latencyMs);
            }
        } else if (ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION.equals(decisionSource)) {
            FlinkAgentsMetricGroupImpl routerMetricGroup =
                    actionMetricGroup.getSubGroup("model_router", entityName);
            routerMetricGroup.getCounter(ROUTING_ESCALATION_COUNT).inc();
            long discardedTokens =
                    longValue(metadata, ModelRouterExecutionMetadataKeys.DISCARDED_TOKENS);
            routerMetricGroup.getCounter(ROUTING_ESCALATED_TOKENS).inc(discardedTokens);
        }
    }

    private static long longValue(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        return value instanceof Number ? Math.max(0L, ((Number) value).longValue()) : 0L;
    }
}
