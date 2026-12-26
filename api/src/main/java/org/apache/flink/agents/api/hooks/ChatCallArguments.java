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

package org.apache.flink.agents.api.hooks;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.chat.messages.ChatMessage;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Chat arguments that a pre-hook can replace. */
@Experimental(since = ApiVersions.V1_0_0)
public final class ChatCallArguments {
    // These names are explicit chat arguments when a request crosses into Python.
    private static final List<String> RESERVED_MODEL_PARAMS =
            List.of("messages", "prompt_args", "tools", "output_schema");

    private final List<ChatMessage> messages;
    @Nullable private final Map<String, Object> promptArgs;
    private final Map<String, Object> modelParams;

    private ChatCallArguments(Builder builder) {
        if (((List<?>) builder.messages)
                .stream().anyMatch(message -> !(message instanceof ChatMessage))) {
            throw new IllegalArgumentException(
                    "Chat hook messages must contain ChatMessage values");
        }
        for (String name : RESERVED_MODEL_PARAMS) {
            if (builder.modelParams.containsKey(name)) {
                throw new IllegalArgumentException("Chat hook modelParams cannot contain " + name);
            }
        }
        messages = List.copyOf(builder.messages);
        promptArgs = builder.promptArgs == null ? null : copyMap(builder.promptArgs);
        modelParams = copyMap(builder.modelParams);
    }

    private static Map<String, Object> copyMap(Map<String, Object> values) {
        return values.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    public static Builder builder(List<ChatMessage> messages) {
        return new Builder(messages);
    }

    /** Start with all arguments of this call. */
    public Builder toBuilder() {
        return builder(messages).setPromptArgs(promptArgs).setModelParams(modelParams);
    }

    public List<ChatMessage> getMessages() {
        return messages;
    }

    @Nullable
    public Map<String, Object> getPromptArgs() {
        return promptArgs;
    }

    public Map<String, Object> getModelParams() {
        return modelParams;
    }

    /** Builder for {@link ChatCallArguments}. */
    public static final class Builder {
        private List<ChatMessage> messages;
        @Nullable private Map<String, Object> promptArgs;
        private final Map<String, Object> modelParams = new LinkedHashMap<>();

        private Builder(List<ChatMessage> messages) {
            this.messages = Objects.requireNonNull(messages);
        }

        public Builder setMessages(List<ChatMessage> messages) {
            this.messages = Objects.requireNonNull(messages);
            return this;
        }

        public Builder setPromptArgs(@Nullable Map<String, Object> promptArgs) {
            this.promptArgs = promptArgs;
            return this;
        }

        /** Replace all per-call model parameters. */
        public Builder setModelParams(@Nullable Map<String, Object> modelParams) {
            this.modelParams.clear();
            if (modelParams != null) {
                this.modelParams.putAll(modelParams);
            }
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
