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

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.tools.Tool;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Arguments before setup request preparation. Null tools selects bound prompt and tools. */
public final class ChatCallRequest {
    private final String modelName;
    private final List<ChatMessage> messages;
    private final Map<String, Object> promptArgs;
    private final Map<String, Object> modelParams;
    private final List<Tool> tools;
    private final Object outputSchema;

    public ChatCallRequest(
            String modelName,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            Map<String, Object> modelParams,
            List<Tool> tools,
            Object outputSchema) {
        this.modelName = Objects.requireNonNull(modelName);
        if (modelName.isBlank()) {
            throw new IllegalArgumentException("Chat hook modelName must not be blank");
        }
        if (((List<?>) messages).stream().anyMatch(message -> !(message instanceof ChatMessage))) {
            throw new IllegalArgumentException(
                    "Chat hook messages must contain ChatMessage values");
        }
        if (tools != null && ((List<?>) tools).stream().anyMatch(tool -> !(tool instanceof Tool))) {
            throw new IllegalArgumentException("Chat hook tools must contain Tool resources");
        }
        this.messages = Objects.requireNonNull(messages);
        this.promptArgs = promptArgs;
        this.modelParams = modelParams == null ? Map.of() : modelParams;
        this.tools = tools;
        this.outputSchema = outputSchema;
        if (tools != null && promptArgs != null) {
            throw new IllegalArgumentException("prompt_args cannot be combined with tools");
        }
    }

    public String getModelName() {
        return modelName;
    }

    public List<ChatMessage> getMessages() {
        return messages;
    }

    public Map<String, Object> getPromptArgs() {
        return promptArgs;
    }

    public Map<String, Object> getModelParams() {
        return modelParams;
    }

    public List<Tool> getTools() {
        return tools;
    }

    public Object getOutputSchema() {
        return outputSchema;
    }
}
