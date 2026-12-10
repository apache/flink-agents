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

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.hooks.ChatCallArguments;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Encodes and decodes chat hook contexts for the language bridge. */
final class ChatHookContextCodec {
    private ChatHookContextCodec() {}

    public static Map<String, Object> encode(ChatHookContext context) {
        ChatCallArguments args = context.getRequest().getArguments();
        validateOutputSchema(args.getOutputSchema());
        Map<String, Object> data = new HashMap<>();
        data.put("name", context.getRequest().getModelName());
        List<Map<String, Object>> messages = new ArrayList<>();
        for (ChatMessage message : args.getMessages()) {
            messages.add(message.toMap());
        }
        data.put("messages", messages);
        data.put("prompt_args", args.getPromptArgs());
        data.put("model_params", args.getModelParams());
        data.put("tools", bridgeTools(args.getTools()));
        data.put("result", context.getResult() == null ? null : context.getResult().toMap());
        data.put(
                "rejection",
                context instanceof HookedChatModelSetup.Context
                        ? ((HookedChatModelSetup.Context) context).getRejection()
                        : null);
        return data;
    }

    private static void validateOutputSchema(Object schema) {
        if (schema != null) {
            throw new IllegalArgumentException(
                    "Cross-language chat hooks do not support output schemas");
        }
    }

    private static List<Tool> bridgeTools(List<?> tools) {
        if (tools != null && !tools.isEmpty()) {
            throw new IllegalArgumentException(
                    "Cross-language chat hooks do not support non-empty tool lists");
        }
        return tools == null ? null : List.of();
    }

    public static ChatHookContext decode(Map<String, Object> data) {
        validateOutputSchema(data.get("output_schema"));
        List<ChatMessage> messages = new ArrayList<>();
        for (Map<String, Object> message : (List<Map<String, Object>>) data.get("messages")) {
            messages.add(ChatMessage.fromMap(message));
        }
        ChatCallArguments args =
                ChatCallArguments.builder(messages)
                        .setPromptArgs((Map<String, Object>) data.get("prompt_args"))
                        .setModelParams((Map<String, Object>) data.get("model_params"))
                        .setTools(bridgeTools((List<?>) data.get("tools")))
                        .build();
        return new HookedChatModelSetup.Context(
                ChatCallRequest.of((String) data.get("name"), args),
                data.get("result") == null
                        ? null
                        : ChatResult.fromMap((Map<String, Object>) data.get("result")),
                (String) data.get("rejection"));
    }
}
