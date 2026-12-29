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

package org.apache.flink.agenticstreams.runtime.tracelog;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.annotation.Internal;

import javax.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Checkpointed identity and original start boundary of an active Agent Run. */
@Internal
public final class AgentRunTrace {
    public String inputRunId;
    public String rootEventId;
    public String rootEventType;
    public String originalStartedAt;
    public String lastExecutionId;

    /** For Flink's POJO serializer. */
    public AgentRunTrace() {}

    public AgentRunTrace(Event root) {
        inputRunId = UUID.randomUUID().toString();
        rootEventId = root.getId().toString();
        rootEventType = root.getType();
    }

    /** Updates this trace for a new attempt and returns its {@link TraceContext}. */
    public TraceContext prepareAttempt(
            String businessKey, @Nullable String agentName, ExecutionTime started) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("rootEventId", rootEventId);
        metadata.put("rootEventType", rootEventType);
        if (originalStartedAt != null) {
            metadata.put("recovered", true);
            metadata.put("originalStartedAt", originalStartedAt);
            metadata.put("previousExecutionId", lastExecutionId);
        } else {
            originalStartedAt = started.timestamp;
        }
        lastExecutionId = UUID.randomUUID().toString();
        return TraceContext.forAgentRun(
                inputRunId, businessKey, agentName, lastExecutionId, metadata);
    }
}
