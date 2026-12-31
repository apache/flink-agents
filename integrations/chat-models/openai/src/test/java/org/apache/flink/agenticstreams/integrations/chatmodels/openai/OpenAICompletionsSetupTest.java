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
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.chat.messages.AudioBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link OpenAICompletionsSetup}. */
class OpenAICompletionsSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ResourceDescriptor.Builder base() {
        return ResourceDescriptor.Builder.newBuilder(OpenAICompletionsSetup.class.getName())
                .addInitialArgument("connection", "conn");
    }

    private static ResourceDescriptor.Builder withTool() {
        return base().addInitialArgument("tools", List.of("add"));
    }

    /**
     * A context that resolves every tool name and sub-agent to a stub tool and the connection name
     * to {@code connection}, which may be null when the test never sends a request.
     */
    private static ResourceContext context(BaseChatModelConnection connection) {
        return new ResourceContext() {
            @Override
            public Resource getResource(String name, ResourceType type) {
                if (type == ResourceType.CHAT_MODEL_CONNECTION) {
                    return connection;
                }
                return type == ResourceType.TOOL ? new StubTool(name) : null;
            }

            @Override
            public Tool getSubagentTool(String subagentName) {
                return new StubTool("delegate_to_" + subagentName);
            }

            @Override
            public String generateAvailableSkillsPrompt(List<String> skillNames) {
                return "";
            }

            @Override
            public List<String> getSkillDirs(List<String> skillNames) {
                return List.of();
            }
        };
    }

    private static OpenAICompletionsSetup opened(ResourceDescriptor descriptor) throws Exception {
        OpenAICompletionsSetup setup = new OpenAICompletionsSetup(descriptor, context(null));
        setup.open();
        return setup;
    }

    @Test
    @DisplayName("Default model applies when the model argument is omitted")
    void testDefaultModel() {
        OpenAICompletionsSetup setup = new OpenAICompletionsSetup(base().build(), NOOP);

        assertThat(setup.getParameters()).containsEntry("model", "gpt-6-luna");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Constructor rejects a blank model instead of defaulting it")
    void testBlankModelRejected(String model) {
        ResourceDescriptor desc = base().addInitialArgument("model", model).build();

        assertThatThrownBy(() -> new OpenAICompletionsSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model: value must not be blank");
    }

    @Test
    @DisplayName("max_completion_tokens reaches the request body under the same name")
    void testMaxCompletionTokensReachesRequestBody() throws Exception {
        JsonNode body =
                requestBody(base().addInitialArgument("max_completion_tokens", 256).build());

        assertThat(body.path("max_completion_tokens").asInt()).isEqualTo(256);
        assertThat(body.has("max_tokens")).isFalse();
    }

    @Test
    @DisplayName("Constructor rejects a max_completion_tokens that is not positive")
    void testNonPositiveMaxCompletionTokensRejected() {
        ResourceDescriptor desc = base().addInitialArgument("max_completion_tokens", 0).build();

        assertThatThrownBy(() -> new OpenAICompletionsSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_completion_tokens");
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "minimal", "low", "medium", "high", "xhigh", "max"})
    @DisplayName("Each accepted reasoning_effort, none included, is sent as configured")
    void testAcceptedReasoningEffortSent(String effort) throws Exception {
        OpenAICompletionsSetup setup =
                opened(base().addInitialArgument("reasoning_effort", effort).build());

        assertThat(setup.getParameters()).containsEntry("reasoning_effort", effort);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid", "None", ""})
    @DisplayName("Constructor rejects an unknown reasoning_effort")
    void testUnknownReasoningEffortRejected(String effort) {
        ResourceDescriptor desc = base().addInitialArgument("reasoning_effort", effort).build();

        assertThatThrownBy(() -> new OpenAICompletionsSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reasoning_effort");
    }

    @Test
    @DisplayName("The default model with a tool is sent reasoning_effort none")
    void testDefaultModelWithToolGetsNone() throws Exception {
        JsonNode body = requestBody(withTool().build());

        assertThat(body.path("model").asText()).isEqualTo("gpt-6-luna");
        assertThat(body.path("reasoning_effort").asText()).isEqualTo("none");
    }

    @ParameterizedTest
    @ValueSource(strings = {"gpt-6-luna", "gpt-6-sol"})
    @DisplayName("A model that calls tools only without reasoning gets none when it has a tool")
    void testKnownModelWithToolGetsNone(String model) throws Exception {
        JsonNode body = requestBody(withTool().addInitialArgument("model", model).build());

        assertThat(body.path("reasoning_effort").asText()).isEqualTo("none");
    }

    @Test
    @DisplayName("Tools added for skills and for sub-agents count as tools")
    void testSkillAndSubagentToolsCount() throws Exception {
        JsonNode withSkill =
                requestBody(base().addInitialArgument("skills", List.of("my-skill")).build());
        JsonNode withSubagent =
                requestBody(base().addInitialArgument("subagents", List.of("child")).build());

        assertThat(withSkill.path("tools").size()).isEqualTo(1);
        assertThat(withSkill.path("reasoning_effort").asText()).isEqualTo("none");
        assertThat(withSubagent.path("tools").size()).isEqualTo(1);
        assertThat(withSubagent.path("reasoning_effort").asText()).isEqualTo("none");
    }

    @Test
    @DisplayName("No reasoning_effort is sent for a known model without tools")
    void testNoDefaultWithoutTools() throws Exception {
        for (String model : List.of("gpt-6-luna", "gpt-6-sol")) {
            JsonNode body = requestBody(base().addInitialArgument("model", model).build());

            assertThat(body.has("tools")).as(model).isFalse();
            assertThat(body.has("reasoning_effort")).as(model).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "gpt-6.2-astra",
                "gpt-6.2-sol",
                "gpt-6.1-sol",
                "gpt-6.1-terra",
                "gpt-6-astra",
                "gpt-5.6-luna",
                "gpt-5.5",
                "gpt-4o-mini"
            })
    @DisplayName("No reasoning_effort is sent for other models, even with a tool")
    void testNoDefaultForOtherModels(String model) throws Exception {
        JsonNode body = requestBody(withTool().addInitialArgument("model", model).build());

        assertThat(body.path("tools").size()).isEqualTo(1);
        assertThat(body.has("reasoning_effort")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"low", "medium", "high"})
    @DisplayName("A configured reasoning_effort is kept on a known model with a tool")
    void testConfiguredReasoningEffortKept(String effort) throws Exception {
        JsonNode body =
                requestBody(withTool().addInitialArgument("reasoning_effort", effort).build());

        assertThat(body.path("reasoning_effort").asText()).isEqualTo(effort);
    }

    @Test
    @DisplayName("A reasoning_effort in additional_kwargs is kept and no default is added")
    void testReasoningEffortInAdditionalKwargsKept() throws Exception {
        ResourceDescriptor desc =
                withTool()
                        .addInitialArgument("additional_kwargs", Map.of("reasoning_effort", "high"))
                        .build();

        assertThat(opened(desc).getParameters())
                .containsEntry("reasoning_effort", "high")
                .doesNotContainKey("additional_kwargs");
        assertThat(requestBody(desc).path("reasoning_effort").asText()).isEqualTo("high");
    }

    @Test
    @DisplayName("The default goes on the request only, never into getParameters()")
    void testDefaultStaysOutOfParameters() throws Exception {
        assertThat(new OpenAICompletionsSetup(withTool().build(), NOOP).getParameters())
                .doesNotContainKey("reasoning_effort");
        assertThat(opened(withTool().build()).getParameters())
                .doesNotContainKey("reasoning_effort");
    }

    @Test
    @DisplayName("A call that switches to a model outside the list gets no default")
    void testCallModelOutsideTheListGetsNoDefault() throws Exception {
        JsonNode body =
                requestBody(
                        withTool().build(),
                        setup ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(
                                                        List.of(
                                                                new ChatMessage(
                                                                        MessageRole.USER, "hi")))
                                                .modelParams(Map.of("model", "gpt-6.2-sol"))
                                                .build()));

        assertThat(body.path("model").asText()).isEqualTo("gpt-6.2-sol");
        assertThat(body.path("tools").size()).isEqualTo(1);
        assertThat(body.has("reasoning_effort")).isFalse();
    }

    @Test
    @DisplayName("A call that switches to a model in the list gets none")
    void testCallModelInTheListGetsNone() throws Exception {
        JsonNode body =
                requestBody(
                        withTool().addInitialArgument("model", "gpt-4o-mini").build(),
                        setup ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(
                                                        List.of(
                                                                new ChatMessage(
                                                                        MessageRole.USER, "hi")))
                                                .modelParams(Map.of("model", "gpt-6-luna"))
                                                .build()));

        assertThat(body.path("model").asText()).isEqualTo("gpt-6-luna");
        assertThat(body.path("reasoning_effort").asText()).isEqualTo("none");
    }

    @Test
    @DisplayName("A reasoning_effort passed for the call is kept and no default is added")
    void testCallReasoningEffortKept() throws Exception {
        JsonNode body =
                requestBody(
                        withTool().build(),
                        setup ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(
                                                        List.of(
                                                                new ChatMessage(
                                                                        MessageRole.USER, "hi")))
                                                .modelParams(Map.of("reasoning_effort", "low"))
                                                .build()));

        assertThat(body.path("reasoning_effort").asText()).isEqualTo("low");
    }

    @Test
    @DisplayName("The tools a call sends decide, not the tools the setup binds")
    void testCallToolsDecide() throws Exception {
        List<ChatMessage> hi = List.of(new ChatMessage(MessageRole.USER, "hi"));
        JsonNode toolsGiven =
                requestBody(
                        base().build(),
                        setup ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(hi)
                                                .promptArgs(null)
                                                .tools(List.of(new StubTool("add")))
                                                .build()));
        JsonNode noTools =
                requestBody(
                        withTool().build(),
                        setup ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(hi)
                                                .promptArgs(null)
                                                .tools(List.of())
                                                .build()));

        assertThat(toolsGiven.path("tools").size()).isEqualTo(1);
        assertThat(toolsGiven.path("reasoning_effort").asText()).isEqualTo("none");
        assertThat(noTools.has("tools")).isFalse();
        assertThat(noTools.has("reasoning_effort")).isFalse();
    }

    @Test
    @DisplayName("Audio requested in additional_kwargs comes back in the requested format")
    void testAudioRequestedInAdditionalKwargs() throws Exception {
        String message =
                "{\"role\":\"assistant\",\"content\":null,\"refusal\":null,\"audio\":{"
                        + "\"id\":\"audio-1\",\"data\":\"aGVsbG8=\",\"expires_at\":4102444800,"
                        + "\"transcript\":\"Hello there\"}}";
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingMessage(message)) {
            OpenAICompletionsConnection connection =
                    new OpenAICompletionsConnection(
                            ResourceDescriptor.Builder.newBuilder(
                                            OpenAICompletionsConnection.class.getName())
                                    .addInitialArgument("api_key", "test-key")
                                    .addInitialArgument("api_base_url", endpoint.baseUrl())
                                    .build(),
                            NOOP);
            try {
                OpenAICompletionsSetup setup =
                        new OpenAICompletionsSetup(
                                base().addInitialArgument("model", "gpt-4o-audio-preview")
                                        .addInitialArgument(
                                                "additional_kwargs",
                                                Map.of(
                                                        "modalities",
                                                        List.of("text", "audio"),
                                                        "audio",
                                                        Map.of("voice", "alloy", "format", "mp3")))
                                        .build(),
                                context(connection));
                setup.open();

                ChatMessage reply =
                        setup.chat(
                                        ChatRequest.builder()
                                                .messages(
                                                        List.of(
                                                                new ChatMessage(
                                                                        MessageRole.USER, "hi")))
                                                .build())
                                .getMessage();

                assertThat(reply.getText()).isEqualTo("Hello there");
                assertThat(((AudioBlock) reply.getBlocks().get(1)).getMediaType())
                        .isEqualTo("audio/mpeg");
                assertThat(MAPPER.readTree(endpoint.lastRequestBody()).at("/audio/format").asText())
                        .isEqualTo("mp3");
            } finally {
                connection.close();
            }
        }
    }

    /**
     * Opens a setup on a connection to a loopback endpoint, sends one chat through the setup with
     * its bound tools and returns the Chat Completions request body the endpoint received.
     */
    private static JsonNode requestBody(ResourceDescriptor setupDescriptor) throws Exception {
        return requestBody(
                setupDescriptor,
                setup -> {
                    setup.chat(
                            ChatRequest.builder()
                                    .messages(List.of(new ChatMessage(MessageRole.USER, "hi")))
                                    .build());
                    return setup.getTools().size();
                });
    }

    /**
     * Opens a setup on a connection to a loopback endpoint, sends what {@code send} sends through
     * the setup and returns the Chat Completions request body the endpoint received.
     */
    private static JsonNode requestBody(
            ResourceDescriptor setupDescriptor, Function<OpenAICompletionsSetup, Object> send)
            throws Exception {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReason("stop")) {
            OpenAICompletionsConnection connection =
                    new OpenAICompletionsConnection(
                            ResourceDescriptor.Builder.newBuilder(
                                            OpenAICompletionsConnection.class.getName())
                                    .addInitialArgument("api_key", "test-key")
                                    .addInitialArgument("api_base_url", endpoint.baseUrl())
                                    .build(),
                            NOOP);
            try {
                OpenAICompletionsSetup setup =
                        new OpenAICompletionsSetup(setupDescriptor, context(connection));
                setup.open();
                Object boundTools = send.apply(setup);
                JsonNode body = MAPPER.readTree(endpoint.lastRequestBody());
                if (boundTools instanceof Integer) {
                    assertThat(body.has("tools")).isEqualTo((Integer) boundTools > 0);
                }
                return body;
            } finally {
                connection.close();
            }
        }
    }

    /** Minimal tool stub; only its name and its presence in the tools list matter. */
    static class StubTool extends Tool {
        StubTool(String name) {
            super(new ToolMetadata(name, "stub", "{\"type\":\"object\"}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return ToolResponse.success(List.of());
        }
    }
}
