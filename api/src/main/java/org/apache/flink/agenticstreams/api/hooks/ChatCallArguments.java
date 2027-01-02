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

package org.apache.flink.agenticstreams.api.hooks;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.apache.flink.agenticstreams.api.utils.StringValidationUtils.optionalNonBlank;
import static org.apache.flink.agenticstreams.api.utils.StringValidationUtils.requireNonBlankStrings;

/** Chat arguments that a pre-hook can replace. */
@Experimental(since = ApiVersions.V1_0_0)
public final class ChatCallArguments {
    // These fields belong to the request or the setup, not per-call provider parameters.
    private static final List<String> RESERVED_MODEL_PARAMS =
            List.of(
                    "model",
                    "messages",
                    "prompt_args",
                    "tools",
                    "output_schema",
                    "schema_instruction");

    private final List<ChatMessage> messages;
    @Nullable private final String modelName;
    private final List<String> toolNames;
    private final Map<String, Object> modelParams;

    private ChatCallArguments(Builder builder) {
        for (Object message : builder.messages) {
            if (!(message instanceof ChatMessage)) {
                throw new IllegalArgumentException(
                        "Chat hook messages must contain ChatMessage values");
            }
        }
        for (String name : RESERVED_MODEL_PARAMS) {
            if (builder.modelParams.containsKey(name)) {
                throw new IllegalArgumentException("Chat hook modelParams cannot contain " + name);
            }
        }
        messages = List.copyOf(builder.messages);
        modelName = optionalNonBlank(builder.modelName, "modelName");
        toolNames = requireNonBlankStrings(builder.toolNames, "toolNames");
        if (new HashSet<>(toolNames).size() != toolNames.size()) {
            throw new IllegalArgumentException("Tool names must be unique");
        }
        modelParams = Collections.unmodifiableMap(new LinkedHashMap<>(builder.modelParams));
    }

    public static Builder builder(List<ChatMessage> messages) {
        return new Builder(messages);
    }

    /** Start with all arguments of this call. */
    public Builder toBuilder() {
        return builder(messages)
                .setModelName(modelName)
                .setToolNames(toolNames)
                .setModelParams(modelParams);
    }

    /** Application messages after prompt rendering, before skill and closing instructions. */
    public List<ChatMessage> getMessages() {
        return messages;
    }

    /** The requested model or deployment within the bound setup, if known. */
    @Nullable
    public String getModelName() {
        return modelName;
    }

    /** Tool resource names for this attempt, in declaration order. */
    public List<String> getToolNames() {
        return toolNames;
    }

    public Map<String, Object> getModelParams() {
        return modelParams;
    }

    /** Builder for {@link ChatCallArguments}. */
    public static final class Builder {
        private List<ChatMessage> messages;
        @Nullable private String modelName;
        private List<String> toolNames = List.of();
        private final Map<String, Object> modelParams = new LinkedHashMap<>();

        private Builder(List<ChatMessage> messages) {
            this.messages = Objects.requireNonNull(messages);
        }

        public Builder setMessages(List<ChatMessage> messages) {
            this.messages = Objects.requireNonNull(messages);
            return this;
        }

        public Builder setModelName(@Nullable String modelName) {
            this.modelName = modelName;
            return this;
        }

        public Builder setToolNames(List<String> toolNames) {
            this.toolNames = Objects.requireNonNull(toolNames);
            return this;
        }

        /** Replace all per-call model parameters. */
        public Builder setModelParams(Map<String, Object> modelParams) {
            this.modelParams.clear();
            this.modelParams.putAll(modelParams);
            return this;
        }

        /** Set one parameter while preserving the others. */
        public Builder setModelParam(String name, @Nullable Object value) {
            modelParams.put(Objects.requireNonNull(name), value);
            return this;
        }

        public ChatCallArguments build() {
            return new ChatCallArguments(this);
        }
    }
}
