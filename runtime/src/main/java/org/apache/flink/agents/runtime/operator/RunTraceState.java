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
import org.apache.flink.annotation.Internal;

import java.util.UUID;

/**
 * Checkpointed identity and original boundaries of a run. Attempt counters and clocks stay local.
 */
@Internal
public final class RunTraceState {
    public String inputRunId;
    public String rootEventId;
    public String rootEventType;
    public String triggerType;
    public String originalStartedAt;
    public String originalReceivedAt;
    public String lastExecutionId;

    /** For Flink's POJO serializer. */
    public RunTraceState() {}

    RunTraceState(Event root, boolean timer, String receivedAt) {
        inputRunId = UUID.randomUUID().toString();
        rootEventId = root.getId().toString();
        rootEventType = root.getType();
        triggerType = timer ? "timer" : "input";
        originalReceivedAt = receivedAt;
    }
}
