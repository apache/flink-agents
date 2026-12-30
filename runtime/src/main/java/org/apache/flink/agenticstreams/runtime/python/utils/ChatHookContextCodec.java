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

package org.apache.flink.agenticstreams.runtime.python.utils;

import org.apache.flink.agenticstreams.api.agents.OutputSchema;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.hooks.ChatCallArguments;
import org.apache.flink.agenticstreams.api.hooks.ChatCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.PythonOutputSchema;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Encodes and decodes chat hook contexts for the language bridge. */
final class ChatHookContextCodec {
    private ChatHookContextCodec() {}

    static Map<String, Object> encode(ChatHookContext context) {
        ChatCallRequest request = context.getRequest();
        Map<String, Object> data = encodeArguments(request.getArguments());
        data.put("setup_name", request.getSetupName());
        data.put("tools_allowed", request.areToolsAllowed());
        data.put("output_schema_description", describeSchema(request.getOutputSchema()));
        ChatResult result = context.getResult();
        data.put("result", result == null ? null : result.toMap());
        return data;
    }

    @Nullable
    private static String describeSchema(@Nullable Object schema) {
        if (schema == null) {
            return null;
        }
        if (schema instanceof Class<?>) {
            return ((Class<?>) schema).getName();
        }
        if (schema instanceof PythonOutputSchema) {
            return ((PythonOutputSchema) schema).getDescription();
        }
        return ((OutputSchema) schema).getSchema().toString();
    }

    private static Map<String, Object> encodeArguments(ChatCallArguments args) {
        Map<String, Object> data = new HashMap<>();
        data.put("model_name", args.getModelName());
        List<Map<String, Object>> messages = new ArrayList<>();
        for (ChatMessage message : args.getMessages()) {
            messages.add(message.toMap());
        }
        data.put("messages", messages);
        data.put("tool_names", args.getToolNames());
        data.put("model_params", args.getModelParams());
        return data;
    }

    @SuppressWarnings("unchecked")
    private static ChatCallArguments decodeArguments(Map<String, Object> data) {
        List<ChatMessage> messages = new ArrayList<>();
        for (Map<String, Object> message : (List<Map<String, Object>>) data.get("messages")) {
            messages.add(ChatMessage.fromMap(message));
        }
        return ChatCallArguments.builder(messages)
                .setModelName((String) data.get("model_name"))
                .setToolNames((List<String>) data.get("tool_names"))
                .setModelParams((Map<String, Object>) data.get("model_params"))
                .build();
    }

    @SuppressWarnings("unchecked")
    static ChatHookChain.Context decode(Map<String, Object> data) {
        String description = (String) data.get("output_schema_description");
        ChatCallRequest request =
                ChatCallRequest.of(
                        (String) data.get("setup_name"),
                        decodeArguments(data),
                        description == null ? null : new PythonOutputSchema(description),
                        (boolean) data.get("tools_allowed"));
        Map<String, Object> result = (Map<String, Object>) data.get("result");
        return new ChatHookChain.Context(
                request, result == null ? null : ChatResult.fromMap(result));
    }

    /** Only the caller owns the fixed request fields and invocation metadata. */
    static Map<String, Object> encodeChanges(ChatHookChain.Context context, boolean post) {
        Map<String, Object> changes =
                post ? new HashMap<>() : encodeArguments(context.getRequest().getArguments());
        if (context.getRejection() != null) {
            changes.put("rejection", context.getRejection());
        }
        ChatMessage replacement = context.getReplacement();
        if (replacement != null) {
            changes.put("message", replacement.toMap());
        }
        return changes;
    }

    @SuppressWarnings("unchecked")
    static ChatHookContext applyChanges(ChatHookContext context, Map<String, Object> changes) {
        if (changes.containsKey("rejection")) {
            return context.rejectChatCall((String) changes.get("rejection"));
        }
        if (changes.containsKey("messages")) {
            context.replaceArguments(decodeArguments(changes));
        }
        if (changes.containsKey("message")) {
            context.setResultMessage(
                    ChatMessage.fromMap((Map<String, Object>) changes.get("message")));
        }
        return context;
    }
}
