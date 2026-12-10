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

package org.apache.flink.agents.runtime.python.utils;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.hooks.ChatCallArguments;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Encodes and decodes chat hook contexts for the language bridge. */
final class ChatHookContextCodec {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ChatHookContextCodec() {}

    public static Map<String, Object> encode(ChatHookContext context) {
        ChatCallArguments args = context.getRequest().getArguments();
        Map<String, Object> data = new HashMap<>();
        data.put("name", context.getRequest().getModelName());
        List<Map<String, Object>> messages = new ArrayList<>();
        for (ChatMessage message : args.getMessages()) {
            messages.add(message.toMap());
        }
        data.put("messages", messages);
        data.put("prompt_args", args.getPromptArgs());
        data.put("model_params", args.getModelParams());
        List<String> tools = null;
        if (args.getTools() != null) {
            tools = new ArrayList<>();
            for (Tool tool : args.getTools()) {
                tools.add(tool.getName());
            }
        }
        data.put("tools", tools);
        if (args.getOutputSchema() != null && !(args.getOutputSchema() instanceof OutputSchema)) {
            throw new IllegalArgumentException(
                    "Cross-language chat hooks require a RowTypeInfo output schema");
        }
        data.put(
                "output_schema",
                args.getOutputSchema() == null
                        ? null
                        : MAPPER.convertValue(args.getOutputSchema(), Map.class));
        data.put("result", context.getResult() == null ? null : context.getResult().toMap());
        data.put(
                "rejection",
                context instanceof HookedChatModelSetup.Context
                        ? ((HookedChatModelSetup.Context) context).getRejection()
                        : null);
        return data;
    }

    public static ChatHookContext decode(Map<String, Object> data, ResourceContext resources) {
        try {
            List<ChatMessage> messages = new ArrayList<>();
            for (Map<String, Object> message : (List<Map<String, Object>>) data.get("messages")) {
                messages.add(ChatMessage.fromMap(message));
            }
            List<Tool> tools = null;
            if (data.get("tools") != null) {
                tools = new ArrayList<>();
                for (String name : (List<String>) data.get("tools")) {
                    tools.add((Tool) resources.getResource(name, ResourceType.TOOL));
                }
            }
            ChatCallArguments args =
                    ChatCallArguments.builder(messages)
                            .setPromptArgs((Map<String, Object>) data.get("prompt_args"))
                            .setModelParams((Map<String, Object>) data.get("model_params"))
                            .setTools(tools)
                            .setOutputSchema(
                                    data.get("output_schema") == null
                                            ? null
                                            : MAPPER.convertValue(
                                                    data.get("output_schema"), OutputSchema.class))
                            .build();
            return new HookedChatModelSetup.Context(
                    ChatCallRequest.of((String) data.get("name"), args),
                    data.get("result") == null
                            ? null
                            : ChatResult.fromMap((Map<String, Object>) data.get("result")),
                    (String) data.get("rejection"));
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("Cannot decode chat hook context", error);
        }
    }
}
