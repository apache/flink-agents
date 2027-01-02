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

package org.apache.flink.agenticstreams.plan;

import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.TestingChatSetup;
import org.apache.flink.agenticstreams.api.event.ToolRequestEvent;
import org.apache.flink.agenticstreams.api.event.ToolResponseEvent;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain.NamedHook;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/** Builders for scripted model replies and tool requests in execution tests. */
public final class ChatFixtures {
    private ChatFixtures() {}

    @SafeVarargs
    public static List<NamedHook> namedHooks(UnaryOperator<ChatHookContext>... hooks) {
        List<NamedHook> named = new ArrayList<>();
        for (int i = 0; i < hooks.length; i++) {
            named.add(new NamedHook("hook" + i, hooks[i]));
        }
        return named;
    }

    public static FunctionTool functionTool(Class<?> owner, String methodName, Class<?>... types)
            throws Exception {
        return FunctionTool.forResource(
                methodName, new JavaFunction(owner, methodName, types), Map.of());
    }

    public static BaseChatModelSetup modelWithCallables(String... names) {
        return new TestingChatSetup(
                new ResourceDescriptor("test", Map.of("connection", "test")), null) {
            @Override
            public List<String> getToolNames() {
                return List.of(names);
            }

            @Override
            public Map<String, Object> getParameters() {
                return Map.of();
            }
        };
    }

    public static ToolCallBlock call(Map<String, Object> data) {
        Map<String, Object> function = (Map<String, Object>) data.get("function");
        return new ToolCallBlock(
                (String) data.get("id"),
                (String) function.get("name"),
                (Map<String, Object>) function.get("arguments"));
    }

    public static ToolRequestEvent request(String model, List<Map<String, Object>> calls) {
        return new ToolRequestEvent(
                model, calls.stream().map(ChatFixtures::call).collect(Collectors.toList()));
    }

    /** Answers a tool request with successful results, as the tool call action does. */
    public static ToolResponseEvent toolResponse(
            ToolRequestEvent request, Map<String, ToolResponse> responses) {
        return new ToolResponseEvent(
                        request.getId(),
                        request.getToolCalls().stream()
                                .filter(call -> responses.containsKey(call.getCallId()))
                                .map(
                                        call ->
                                                responses
                                                        .get(call.getCallId())
                                                        .withCall(call.getCallId(), call.getName()))
                                .collect(Collectors.toList()))
                .withChatRequestId(request.getChatRequestId());
    }

    /** Returns the response to a call. */
    public static ToolResponse responseFor(ToolResponseEvent event, String callId) {
        return event.getResponses().stream()
                .filter(response -> callId.equals(response.getCallId()))
                .findFirst()
                .orElseThrow();
    }

    public static ChatResult response(String text) {
        return new ChatResult(
                org.apache.flink.agenticstreams.api.chat.messages.ChatMessage.assistant(
                        text.isEmpty() ? List.of() : List.of(new TextBlock(text))));
    }

    public static ChatResult response(String text, List<Map<String, Object>> calls) {
        return response(text, calls, Map.of());
    }

    public static ChatResult response(String text, Map<String, Object> fields) {
        return response(text, List.of(), fields);
    }

    public static ChatResult response(
            String text, List<Map<String, Object>> calls, Map<String, Object> fields) {
        List<ContentBlock> blocks = new ArrayList<>();
        if (!text.isEmpty()) blocks.add(new TextBlock(text));
        calls.forEach(c -> blocks.add(call(c)));
        String reason = (String) fields.get("finish_reason");
        Object input = fields.get("promptTokens");
        Object output = fields.get("completionTokens");
        return new ChatResult(
                org.apache.flink.agenticstreams.api.chat.messages.ChatMessage.assistant(blocks),
                (String) fields.get("model_name"),
                null,
                new TokenUsage(
                        input instanceof Number ? ((Number) input).longValue() : null,
                        output instanceof Number ? ((Number) output).longValue() : null),
                reason,
                Map.of());
    }
}
