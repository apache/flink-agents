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

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static java.util.Collections.singletonMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link AzureOpenAIChatModelSetup}. */
class AzureOpenAIChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    /** Rejects a member that appears twice, so a token limit sent twice fails the test. */
    private static final ObjectMapper STRICT_JSON =
            new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private static ResourceDescriptor.Builder descriptorBuilder() {
        return ResourceDescriptor.Builder.newBuilder(AzureOpenAIChatModelSetup.class.getName())
                .addInitialArgument("connection", "test");
    }

    private static ResourceDescriptor.Builder chatDescriptor() {
        return descriptorBuilder().addInitialArgument("model", "my-deployment");
    }

    private static AzureOpenAIChatModelConnection connection(
            FakeOpenAICompletionsEndpoint endpoint) {
        return new AzureOpenAIChatModelConnection(
                ResourceDescriptor.Builder.newBuilder(
                                AzureOpenAIChatModelConnection.class.getName())
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("api_version", "2024-10-21")
                        .addInitialArgument("azure_endpoint", endpoint.baseUrl())
                        .addInitialArgument("azure_url_path_mode", "LEGACY")
                        .build(),
                NOOP);
    }

    private static AzureOpenAIChatModelSetup openSetup(
            ResourceDescriptor descriptor, AzureOpenAIChatModelConnection connection)
            throws Exception {
        AzureOpenAIChatModelSetup setup =
                new AzureOpenAIChatModelSetup(
                        descriptor,
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        return setup;
    }

    private static JsonNode requestBody(ResourceDescriptor descriptor) throws Exception {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReason("stop")) {
            AzureOpenAIChatModelConnection connection = connection(endpoint);
            try {
                AzureOpenAIChatModelSetup setup = openSetup(descriptor, connection);
                setup.chat(
                        ChatRequest.builder()
                                .messages(List.of(new ChatMessage(MessageRole.USER, "hi")))
                                .build());
                return STRICT_JSON.readTree(endpoint.lastRequestBody());
            } finally {
                connection.close();
            }
        }
    }

    @Test
    void minimalSetupOnlyIncludesTheDeploymentName() {
        AzureOpenAIChatModelSetup setup =
                new AzureOpenAIChatModelSetup(chatDescriptor().build(), NOOP);

        assertThat(setup.getParameters()).isEqualTo(Map.of("model", "my-deployment"));
    }

    @Test
    @DisplayName("getParameters includes all explicitly-set fields")
    void testGetParametersAllFields() {
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("model", "my-deployment")
                        .addInitialArgument("model_of_azure_deployment", "gpt-4o")
                        .addInitialArgument("temperature", 0.3d)
                        .addInitialArgument("max_completion_tokens", 500)
                        .build();
        AzureOpenAIChatModelSetup setup = new AzureOpenAIChatModelSetup(desc, NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params)
                .containsEntry("model", "my-deployment")
                .containsEntry("model_of_azure_deployment", "gpt-4o")
                .containsEntry("temperature", 0.3d)
                .containsEntry("max_completion_tokens", 500);
    }

    @Test
    void yamlMergesExtrasBeforeValidation(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("azure.yaml");
        Files.writeString(
                yaml,
                String.join(
                        "\n",
                        "chat_model_setups:",
                        "  - name: chat",
                        "    clazz: azure_openai",
                        "    type: java",
                        "    connection: azure",
                        "    model: ' '",
                        "    temperature: -1",
                        "    max_completion_tokens: -1",
                        "    timeout: -1",
                        "    extra_headers: {X-Route: 1}",
                        "    additional_kwargs:",
                        "      timeout: '2500 ms'",
                        "      extra_headers: {X-Route: setup}",
                        "      model: deployment",
                        "      temperature: '0'",
                        "      max_completion_tokens: '2147483647'",
                        "      seed: 7"));
        ResourceDescriptor descriptor =
                (ResourceDescriptor)
                        YamlLoader.buildAgents(yaml)
                                .getSharedResources()
                                .get(ResourceType.CHAT_MODEL)
                                .get("chat");
        assertThat(descriptor.getClazz()).isEqualTo(AzureOpenAIChatModelSetup.class.getName());
        AzureOpenAIChatModelSetup setup = new AzureOpenAIChatModelSetup(descriptor, NOOP);
        assertThat(setup.getParameters())
                .containsEntry("model", "deployment")
                .containsEntry("temperature", 0.0d)
                .containsEntry("max_completion_tokens", Integer.MAX_VALUE)
                .containsEntry("timeout", Duration.ofMillis(2500))
                .containsEntry("extra_headers", Map.of("X-Route", "setup"))
                .containsEntry("seed", 7)
                .doesNotContainKey("additional_kwargs");
    }

    private static Stream<Arguments> invalidModelOptions() {
        return Stream.of(
                Arguments.of("model", " "),
                Arguments.of("model", null),
                Arguments.of("model_of_azure_deployment", " "),
                Arguments.of("temperature", 2.1),
                Arguments.of("temperature", -0.1),
                Arguments.of("temperature", Double.NaN),
                Arguments.of("max_completion_tokens", 0),
                Arguments.of("max_completion_tokens", -1),
                Arguments.of("max_completion_tokens", 1.5),
                Arguments.of("max_completion_tokens", 2147483648L),
                Arguments.of("max_completion_tokens", 4294967297L),
                Arguments.of("timeout", -1),
                Arguments.of("timeout", 2147483648L),
                Arguments.of("extra_headers", Map.of("X-Route", 1)),
                Arguments.of("extra_headers", Map.of("Api-Key", "secret")),
                Arguments.of("extra_headers", Map.of("X-Route", "a", "x-route", "b")),
                Arguments.of("extra_headers", Map.of("Bad Name", "secret")),
                Arguments.of("extra_headers", Map.of("X-Route", "secret\r\n")),
                Arguments.of("extra_headers", Map.of("X-Route", "secret\u0001value")),
                Arguments.of("extra_headers", Map.of("X-Route", "secret\u00e9")),
                Arguments.of("extra_headers", Map.of("X-Route", " secret")),
                Arguments.of("extra_query", Map.of(1, "secret")),
                Arguments.of("extra_query", Map.of("API-Version", "secret")),
                Arguments.of("additional_kwargs", null));
    }

    @ParameterizedTest
    @MethodSource("invalidModelOptions")
    void rejectsInvalidValuesInSetupAndExtras(String key, Object value) {
        ResourceDescriptor named = chatDescriptor().addInitialArgument(key, value).build();
        ResourceDescriptor extra =
                chatDescriptor()
                        .addInitialArgument("additional_kwargs", singletonMap(key, value))
                        .build();
        for (ResourceDescriptor descriptor : List.of(named, extra)) {
            assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(descriptor, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key)
                    .hasMessageNotContaining("secret");
        }
    }

    @ParameterizedTest
    @MethodSource("requestFields")
    void rejectsRequestFieldsInExtras(String key, Object value) {
        ResourceDescriptor descriptor =
                chatDescriptor()
                        .addInitialArgument("additional_kwargs", Map.of(key, value))
                        .build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void rejectsLegacyTopLevelTokenLimit() {
        ResourceDescriptor descriptor =
                chatDescriptor().addInitialArgument("max_tokens", 256).build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_tokens");
    }

    @Test
    @DisplayName("max_completion_tokens reaches the request body under the same name")
    void testMaxCompletionTokensReachesRequestBody() throws Exception {
        JsonNode body =
                requestBody(
                        chatDescriptor().addInitialArgument("max_completion_tokens", 256).build());

        assertThat(body.path("max_completion_tokens").asInt()).isEqualTo(256);
        assertThat(body.has("max_tokens")).isFalse();
    }

    @Test
    @DisplayName("An unset token limit sends neither field")
    void testUnsetTokenLimitSendsNeitherField() throws Exception {
        JsonNode body = requestBody(chatDescriptor().build());

        assertThat(body.has("max_completion_tokens")).isFalse();
        assertThat(body.has("max_tokens")).isFalse();
    }

    @Test
    @DisplayName("max_tokens in additional_kwargs is sent as is, for deployments that need it")
    void testMaxTokensInAdditionalKwargsPassesThrough() throws Exception {
        JsonNode body =
                requestBody(
                        chatDescriptor()
                                .addInitialArgument("additional_kwargs", Map.of("max_tokens", 256))
                                .build());

        assertThat(body.path("max_tokens").asInt()).isEqualTo(256);
        assertThat(body.has("max_completion_tokens")).isFalse();
    }

    @Test
    void logProbabilitiesAreOnlyAvailableAsProviderExtras() throws Exception {
        Map<String, Object> extras = Map.of("logprobs", true, "top_logprobs", 3);
        for (Map.Entry<String, Object> entry : extras.entrySet()) {
            ResourceDescriptor named =
                    chatDescriptor().addInitialArgument(entry.getKey(), entry.getValue()).build();
            assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(named, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(entry.getKey());
        }

        JsonNode body =
                requestBody(
                        chatDescriptor().addInitialArgument("additional_kwargs", extras).build());
        assertThat(body.path("logprobs").booleanValue()).isTrue();
        assertThat(body.path("top_logprobs").intValue()).isEqualTo(3);
    }

    @Test
    void explicitFalseLogprobsIsForwarded() throws Exception {
        JsonNode body =
                requestBody(
                        chatDescriptor()
                                .addInitialArgument("additional_kwargs", Map.of("logprobs", false))
                                .build());

        assertThat(body.path("logprobs").isBoolean()).isTrue();
        assertThat(body.path("logprobs").booleanValue()).isFalse();
    }

    @Test
    void forwardsNestedBodyFieldsWithoutTransportOptions() throws Exception {
        Map<String, Object> nested = Map.of("filters", List.of(Map.of("enabled", true)));
        JsonNode body =
                requestBody(
                        chatDescriptor()
                                .addInitialArgument("extra_headers", Map.of("X-Route", "setup"))
                                .addInitialArgument("extra_query", Map.of("route", "setup"))
                                .addInitialArgument("timeout", "5 s")
                                .addInitialArgument(
                                        "additional_kwargs",
                                        Map.of(
                                                "extra_body",
                                                nested,
                                                "data_sources",
                                                List.of(nested)))
                                .build());
        assertThat(body.path("extra_body")).isEqualTo(STRICT_JSON.valueToTree(nested));
        assertThat(body.path("data_sources")).isEqualTo(STRICT_JSON.valueToTree(List.of(nested)));
        assertThat(body.has("filters")).isFalse();
        for (String key : List.of("extra_headers", "extra_query", "timeout")) {
            assertThat(body.has(key)).as(key).isFalse();
        }
    }

    @Test
    void overridesReplaceWholeValuesForOneRequest() throws Exception {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReason("stop")) {
            AzureOpenAIChatModelConnection connection = connection(endpoint);
            try {
                ResourceDescriptor descriptor =
                        chatDescriptor()
                                .addInitialArgument("model_of_azure_deployment", "gpt-4o-mini")
                                .addInitialArgument("temperature", 0.2)
                                .addInitialArgument("max_completion_tokens", 42)
                                .addInitialArgument(
                                        "additional_kwargs",
                                        Map.of("seed", 7, "metadata", Map.of("setup", "a")))
                                .build();
                AzureOpenAIChatModelSetup setup = openSetup(descriptor, connection);
                List<ChatMessage> messages = List.of(new ChatMessage(MessageRole.USER, "hi"));
                setup.chat(ChatRequest.builder().messages(messages).build());
                JsonNode initial = STRICT_JSON.readTree(endpoint.lastRequestBody());
                assertThat(initial.path("seed").intValue()).isEqualTo(7);
                assertThat(initial.has("model_of_azure_deployment")).isFalse();

                Map<String, Object> overrides =
                        Map.of(
                                "model",
                                "another-deployment",
                                "model_of_azure_deployment",
                                "gpt-4.1",
                                "temperature",
                                "2",
                                "max_completion_tokens",
                                "1",
                                "seed",
                                9,
                                "logprobs",
                                true,
                                "top_logprobs",
                                3,
                                "metadata",
                                Map.of("call", "b"));
                assertThat(
                                setup.chat(
                                                ChatRequest.builder()
                                                        .messages(messages)
                                                        .modelParams(overrides)
                                                        .build())
                                        .getModel())
                        .isEqualTo("gpt-4.1");
                JsonNode body = STRICT_JSON.readTree(endpoint.lastRequestBody());
                assertThat(body.path("model").textValue()).isEqualTo("another-deployment");
                assertThat(body.path("temperature").doubleValue()).isEqualTo(2.0);
                assertThat(body.path("max_completion_tokens").intValue()).isOne();
                assertThat(body.path("seed").intValue()).isEqualTo(9);
                assertThat(body.path("logprobs").booleanValue()).isTrue();
                assertThat(body.path("top_logprobs").intValue()).isEqualTo(3);
                assertThat(body.path("metadata"))
                        .isEqualTo(STRICT_JSON.valueToTree(Map.of("call", "b")));
                assertThat(body.has("additional_kwargs")).isFalse();
                assertThat(body.has("model_of_azure_deployment")).isFalse();

                assertThat(
                                setup.chat(
                                                ChatRequest.builder()
                                                        .messages(messages)
                                                        .promptArgs(null)
                                                        .tools(List.of())
                                                        .build())
                                        .getModel())
                        .isEqualTo("gpt-4o-mini");
                JsonNode restored = STRICT_JSON.readTree(endpoint.lastRequestBody());
                assertThat(restored).isEqualTo(initial);
                assertThat(restored.path("model").textValue()).isEqualTo("my-deployment");
                assertThat(restored.path("temperature").doubleValue()).isEqualTo(0.2);
                assertThat(restored.path("max_completion_tokens").intValue()).isEqualTo(42);
                assertThat(restored.path("seed").intValue()).isEqualTo(7);
                assertThat(restored.has("logprobs")).isFalse();
                assertThat(restored.has("top_logprobs")).isFalse();
                assertThat(restored.path("metadata"))
                        .isEqualTo(STRICT_JSON.valueToTree(Map.of("setup", "a")));

                Map<String, Object> nullable = new HashMap<>();
                nullable.put("temperature", null);
                nullable.put("max_completion_tokens", null);
                nullable.put("model_of_azure_deployment", null);
                assertThat(
                                setup.chat(
                                                ChatRequest.builder()
                                                        .messages(messages)
                                                        .promptArgs(null)
                                                        .tools(List.of())
                                                        .modelParams(nullable)
                                                        .build())
                                        .getModel())
                        .isNull();
                JsonNode cleared = STRICT_JSON.readTree(endpoint.lastRequestBody());
                assertThat(cleared.path("temperature").isNull()).isTrue();
                assertThat(cleared.path("max_completion_tokens").isNull()).isTrue();
                assertThat(cleared.has("model_of_azure_deployment")).isFalse();
            } finally {
                connection.close();
            }
        }
    }

    private static Stream<Arguments> requestFields() {
        return Stream.of("messages", "tools", "output_schema", "additional_kwargs")
                .map(key -> Arguments.of(key, Map.of()));
    }

    @ParameterizedTest
    @MethodSource({"invalidModelOptions", "requestFields"})
    void invalidOverridesNeverReachHttp(String key, Object value) throws Exception {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReason("stop")) {
            AzureOpenAIChatModelConnection connection = connection(endpoint);
            try {
                AzureOpenAIChatModelSetup setup = openSetup(chatDescriptor().build(), connection);
                List<ChatMessage> messages = List.of(new ChatMessage(MessageRole.USER, "hi"));
                assertThatThrownBy(
                                () ->
                                        setup.chat(
                                                ChatRequest.builder()
                                                        .messages(messages)
                                                        .modelParams(singletonMap(key, value))
                                                        .build()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(key);
                assertThat(endpoint.lastRequestBody()).isNull();
            } finally {
                connection.close();
            }
        }
    }

    @Test
    @DisplayName("Extends BaseChatModelSetup")
    void testInheritance() {
        ResourceDescriptor desc = descriptorBuilder().addInitialArgument("model", "m").build();
        assertThat(new AzureOpenAIChatModelSetup(desc, NOOP))
                .isInstanceOf(BaseChatModelSetup.class);
    }

    @Test
    @DisplayName("model field is preserved through descriptor round-trip")
    void testModelFieldRoundtrip() {
        ResourceDescriptor desc =
                descriptorBuilder().addInitialArgument("model", "test-deployment").build();
        AzureOpenAIChatModelSetup setup = new AzureOpenAIChatModelSetup(desc, NOOP);
        assertThat(setup.getParameters()).containsEntry("model", "test-deployment");
    }

    @Test
    void missingModelIsRejectedAtConstruction() {
        ResourceDescriptor descriptor = descriptorBuilder().build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
    }
}
