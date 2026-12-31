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
package org.apache.flink.agenticstreams.integrations.chatmodels.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.openai.core.ObjectMappers;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link VLLMChatModelSetup}. */
class VLLMChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static ResourceDescriptor.Builder descriptorBuilder() {
        return ResourceDescriptor.Builder.newBuilder(VLLMChatModelSetup.class.getName());
    }

    @Test
    @DisplayName("Constructor throws when model is missing: vLLM has no default model")
    void testConstructorMissingModel() {
        ResourceDescriptor desc =
                descriptorBuilder().addInitialArgument("connection", "vllm").build();
        assertThatThrownBy(() -> new VLLMChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model")
                .hasMessageContaining("required");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Constructor throws when model is blank")
    void testConstructorBlankModel(String model) {
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("connection", "vllm")
                        .addInitialArgument("model", model)
                        .build();
        assertThatThrownBy(() -> new VLLMChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model: value must not be blank");
    }

    @Test
    @DisplayName("getParameters carries the served model name and configured options")
    void testGetParameters() {
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("connection", "vllm")
                        .addInitialArgument("model", "Qwen/Qwen2.5-7B-Instruct")
                        .addInitialArgument("temperature", 0.3d)
                        .addInitialArgument("reasoning_effort", "high")
                        .addInitialArgument("max_completion_tokens", 512)
                        .build();
        VLLMChatModelSetup setup = new VLLMChatModelSetup(desc, NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params)
                .containsEntry("model", "Qwen/Qwen2.5-7B-Instruct")
                .containsEntry("temperature", 0.3d)
                .containsEntry("reasoning_effort", "high")
                .containsEntry("max_completion_tokens", 512);
    }

    @Test
    void vllmValidatesItsOwnSetupOptions() {
        for (Map.Entry<String, Object> invalid :
                Map.<String, Object>of(
                                "store",
                                false,
                                "top_p",
                                0,
                                "parallel_tool_calls",
                                "maybe",
                                "reasoning",
                                Map.of("effort", "high"),
                                "logprobs",
                                true,
                                "top_logprobs",
                                3)
                        .entrySet()) {
            ResourceDescriptor descriptor =
                    descriptorBuilder()
                            .addInitialArgument("connection", "conn")
                            .addInitialArgument("model", "served")
                            .addInitialArgument(invalid.getKey(), invalid.getValue())
                            .build();
            assertThatThrownBy(() -> new VLLMChatModelSetup(descriptor, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(invalid.getKey());
        }
    }

    @Test
    void vllmOmitsOpenAIDefaultsAndValidatesOverrides() throws Exception {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReason("stop")) {
            VLLMChatModelConnection connection =
                    new VLLMChatModelConnection(
                            ResourceDescriptor.Builder.newBuilder(
                                            VLLMChatModelConnection.class.getName())
                                    .addInitialArgument("api_base_url", endpoint.baseUrl())
                                    .addInitialArgument("default_query", Map.of("route", "served"))
                                    .build(),
                            NOOP);
            try {
                VLLMChatModelSetup setup =
                        new VLLMChatModelSetup(
                                descriptorBuilder()
                                        .addInitialArgument("connection", "conn")
                                        .addInitialArgument("model", "gpt-6-luna")
                                        .addInitialArgument("extra_query", Map.of("version", "v1"))
                                        .addInitialArgument(
                                                "additional_kwargs",
                                                Map.of(
                                                        "top_k",
                                                        20,
                                                        "chat_template_kwargs",
                                                        Map.of("enable_thinking", false),
                                                        "top_p",
                                                        "0.7",
                                                        "parallel_tool_calls",
                                                        "false"))
                                        .build(),
                                TestResourceContexts.fromGetResource((name, type) -> connection));
                setup.open();
                List<ChatMessage> messages = List.of(ChatMessage.user("hi"));
                setup.chat(
                        ChatRequest.builder()
                                .messages(messages)
                                .promptArgs(null)
                                .tools(List.of(new OpenAICompletionsSetupTest.StubTool("echo")))
                                .modelParams(Map.of("top_k", 8))
                                .build());
                assertThat(endpoint.lastQuery().split("&"))
                        .containsExactlyInAnyOrder("route=served", "version=v1");
                JsonNode body = ObjectMappers.jsonMapper().readTree(endpoint.lastRequestBody());
                assertThat(body.has("store")).isFalse();
                assertThat(body.has("reasoning_effort")).isFalse();
                assertThat(body.path("top_p").doubleValue()).isEqualTo(0.7);
                assertThat(body.path("top_k").intValue()).isEqualTo(8);
                assertThat(body.at("/chat_template_kwargs/enable_thinking"))
                        .isEqualTo(BooleanNode.FALSE);
                assertThat(body.has("extra_body")).isFalse();
                assertThat(body.has("extra_query")).isFalse();
                assertThat(body.path("parallel_tool_calls").isBoolean()).isTrue();
                assertThat(body.path("parallel_tool_calls").booleanValue()).isFalse();
                setup.chat(
                        ChatRequest.builder()
                                .messages(messages)
                                .promptArgs(null)
                                .tools(List.of())
                                .modelParams(Collections.singletonMap("top_p", null))
                                .build());
                body = ObjectMappers.jsonMapper().readTree(endpoint.lastRequestBody());
                assertThat(body.path("top_p").isNull()).isTrue();
                assertThat(body.path("top_k").intValue()).isEqualTo(20);
                assertThat(setup.getParameters()).containsEntry("top_p", 0.7);
                assertThatThrownBy(
                                () ->
                                        setup.chat(
                                                ChatRequest.builder()
                                                        .messages(messages)
                                                        .promptArgs(null)
                                                        .tools(List.of())
                                                        .modelParams(Map.of("top_p", 0))
                                                        .build()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("top_p");
                assertThatThrownBy(
                                () ->
                                        setup.chat(
                                                ChatRequest.builder()
                                                        .messages(messages)
                                                        .modelParams(
                                                                Map.of(
                                                                        "additional_kwargs",
                                                                        Map.of("top_p", 1)))
                                                        .build()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("additional_kwargs");
            } finally {
                connection.close();
            }
        }
    }
}
