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

package org.apache.flink.agents.api.resource;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;

/**
 * Type enum of resource.
 *
 * <p>Currently, support chat models, decision models, embedding models, media models, media model
 * connections, rerank models and connections, vector stores, tools, and prompts.
 */
public enum ResourceType {
    CHAT_MODEL("chat_model"),
    CHAT_MODEL_CONNECTION("chat_model_connection"),
    DECISION_MODEL("decision_model"),
    DECISION_MODEL_CONNECTION("decision_model_connection"),
    EMBEDDING_MODEL("embedding_model"),
    EMBEDDING_MODEL_CONNECTION("embedding_model_connection"),
    MEDIA_MODEL("media_model"),
    MEDIA_MODEL_CONNECTION("media_model_connection"),
    @Experimental(since = ApiVersions.V1_0_0)
    RERANK_MODEL("rerank_model"),
    @Experimental(since = ApiVersions.V1_0_0)
    RERANK_MODEL_CONNECTION("rerank_model_connection"),
    VECTOR_STORE("vector_store"),
    PROMPT("prompt"),
    @Experimental(since = ApiVersions.V1_0_0)
    HOOK("hook"),
    TOOL("tool"),
    MCP_SERVER("mcp_server"),
    SKILLS("skills"),
    MODEL_ROUTER("model_router"),
    AGENT("agent");

    private final String value;

    ResourceType(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    /**
     * Get ResourceType from string value.
     *
     * @param value the string value
     * @return the corresponding ResourceType
     * @throws IllegalArgumentException if no matching ResourceType is found
     */
    public static ResourceType fromValue(String value) {
        for (ResourceType type : ResourceType.values()) {
            if (type.value.equals(value)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown ResourceType value: " + value);
    }
}
