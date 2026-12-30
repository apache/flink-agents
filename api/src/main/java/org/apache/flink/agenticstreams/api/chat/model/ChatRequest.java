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

package org.apache.flink.agenticstreams.api.chat.model;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.tools.Tool;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A single call to a {@link BaseChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class ChatRequest {
    private final List<ChatMessage> messages;
    @Nullable private final Map<String, Object> promptArgs;
    private final Map<String, Object> modelParams;
    @Nullable private final List<Tool> tools;
    @Nullable private final Object outputSchema;
    @Nullable private final String schemaInstruction;

    private ChatRequest(Builder builder) {
        messages = List.copyOf(Objects.requireNonNull(builder.messages, "messages"));
        promptArgs = builder.promptArgs == null ? null : copyParams(builder.promptArgs);
        modelParams = copyParams(builder.modelParams);
        tools = builder.tools == null ? null : List.copyOf(builder.tools);
        outputSchema = builder.outputSchema;
        schemaInstruction = builder.schemaInstruction;
    }

    // A null value can explicitly clear a model parameter or fill a prompt variable.
    private static Map<String, Object> copyParams(Map<String, Object> params) {
        return params.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(params));
    }

    public static Builder builder() {
        return new Builder();
    }

    public List<ChatMessage> getMessages() {
        return messages;
    }

    /** Returns the template arguments, or null to skip rendering the bound prompt. */
    @Nullable
    public Map<String, Object> getPromptArgs() {
        return promptArgs;
    }

    public Map<String, Object> getModelParams() {
        return modelParams;
    }

    /** Returns the explicit tools, or null to use the setup's tools and skill discovery. */
    @Internal
    @Nullable
    public List<Tool> getTools() {
        return tools;
    }

    /** Returns the schema to apply natively on this call. */
    @Internal
    @Nullable
    public Object getOutputSchema() {
        return outputSchema;
    }

    @Internal
    @Nullable
    public String getSchemaInstruction() {
        return schemaInstruction;
    }

    /** By default the setup renders its bound prompt and binds its tools. */
    public static final class Builder {
        private List<ChatMessage> messages;
        @Nullable private Map<String, Object> promptArgs = Map.of();
        private Map<String, Object> modelParams = Map.of();
        @Nullable private List<Tool> tools;
        @Nullable private Object outputSchema;
        @Nullable private String schemaInstruction;

        private Builder() {}

        /** Set the conversation messages. Required, but may be empty for a prompt-only call. */
        public Builder messages(List<ChatMessage> messages) {
            this.messages = messages;
            return this;
        }

        /**
         * Render the bound prompt with these variables (empty by default). Pass null to skip it.
         */
        public Builder promptArgs(@Nullable Map<String, Object> promptArgs) {
            this.promptArgs = promptArgs;
            return this;
        }

        /** Override model parameters for this call. A null value clears a nullable option. */
        public Builder modelParams(Map<String, Object> modelParams) {
            this.modelParams = Objects.requireNonNull(modelParams, "modelParams");
            return this;
        }

        /**
         * Explicit tools replace the bound tools and omit skill discovery. An empty list disables
         * tools.
         */
        @Internal
        public Builder tools(@Nullable List<Tool> tools) {
            this.tools = tools;
            return this;
        }

        /** Set the schema the provider should apply natively. */
        @Internal
        public Builder outputSchema(@Nullable Object outputSchema) {
            this.outputSchema = outputSchema;
            return this;
        }

        /** Add a request-only instruction independently of prompt rendering and tool binding. */
        @Internal
        public Builder schemaInstruction(@Nullable String schemaInstruction) {
            this.schemaInstruction = schemaInstruction;
            return this;
        }

        public ChatRequest build() {
            return new ChatRequest(this);
        }
    }
}
