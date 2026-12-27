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

package org.apache.flink.agents.api;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.annotation.Stable;

import java.util.Map;

/**
 * Compile-time constants for built-in event types.
 *
 * <p>Usage: {@code @Action(EventType.InputEvent)}.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class EventType {

    public static final String InputEvent = "_input_event";
    public static final String OutputEvent = "_output_event";
    public static final String ChatRequestEvent = "_chat_request_event";
    public static final String ChatResponseEvent = "_chat_response_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String DecisionRequestEvent = "_decision_request_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String DecisionResponseEvent = "_decision_response_event";

    public static final String ToolRequestEvent = "_tool_request_event";
    public static final String ToolResponseEvent = "_tool_response_event";
    public static final String ContextRetrievalRequestEvent = "_context_retrieval_request_event";
    public static final String ContextRetrievalResponseEvent = "_context_retrieval_response_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String ModelRoutingEvent = "_model_routing_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String ShortTermWriteEvent = "_short_term_write_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String ShortTermReadEvent = "_short_term_read_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String SensoryWriteEvent = "_sensory_write_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String SensoryReadEvent = "_sensory_read_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String LongTermUpdateEvent = "_long_term_update_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String LongTermGetEvent = "_long_term_get_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String LongTermSearchEvent = "_long_term_search_event";

    @Experimental(since = ApiVersions.V1_0_0)
    public static final String AgentRunBeginEvent = "_agent_run_begin_event";

    private static final Map<String, String> ALL_CONSTANTS =
            Map.ofEntries(
                    Map.entry("InputEvent", InputEvent),
                    Map.entry("OutputEvent", OutputEvent),
                    Map.entry("ChatRequestEvent", ChatRequestEvent),
                    Map.entry("ChatResponseEvent", ChatResponseEvent),
                    Map.entry("DecisionRequestEvent", DecisionRequestEvent),
                    Map.entry("DecisionResponseEvent", DecisionResponseEvent),
                    Map.entry("ToolRequestEvent", ToolRequestEvent),
                    Map.entry("ToolResponseEvent", ToolResponseEvent),
                    Map.entry("ContextRetrievalRequestEvent", ContextRetrievalRequestEvent),
                    Map.entry("ContextRetrievalResponseEvent", ContextRetrievalResponseEvent),
                    Map.entry("ModelRoutingEvent", ModelRoutingEvent),
                    Map.entry("ShortTermWriteEvent", ShortTermWriteEvent),
                    Map.entry("ShortTermReadEvent", ShortTermReadEvent),
                    Map.entry("SensoryWriteEvent", SensoryWriteEvent),
                    Map.entry("SensoryReadEvent", SensoryReadEvent),
                    Map.entry("LongTermUpdateEvent", LongTermUpdateEvent),
                    Map.entry("LongTermGetEvent", LongTermGetEvent),
                    Map.entry("LongTermSearchEvent", LongTermSearchEvent),
                    Map.entry("AgentRunBeginEvent", AgentRunBeginEvent));

    /**
     * Returns the built-in event type constants as a name-to-value map for condition expressions.
     */
    @Internal
    public static Map<String, String> allConstants() {
        return ALL_CONSTANTS;
    }

    private EventType() {}
}
