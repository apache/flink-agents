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

package org.apache.flink.agenticstreams.integrations.chatmodels.bedrock;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ThrottlingException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Tests for {@link BedrockChatModelSetup}. */
class BedrockChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static BedrockChatModelSetup setup(Map<String, Object> options) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("connection", "conn");
        arguments.put("model", "test-model");
        arguments.putAll(options);
        return new BedrockChatModelSetup(
                new ResourceDescriptor(ResourceName.ChatModel.BEDROCK_SETUP, arguments), NOOP);
    }

    @Test
    void omittedTemperatureStaysOffTheRequestEvenWithTokenLimit() throws Exception {
        BedrockChatModelConnection connection =
                new BedrockChatModelConnection(
                        new ResourceDescriptor(
                                ResourceName.ChatModel.BEDROCK_CONNECTION,
                                Map.of("region", "us-west-2")),
                        NOOP);
        try {
            List<ChatMessage> messages = List.of(ChatMessage.user("hello"));
            ConverseRequest defaults =
                    connection.buildRequest(messages, null, setup(Map.of()).getParameters(), null);
            assertThat(defaults.inferenceConfig()).isNull();
            assertThat(defaults.additionalModelRequestFields()).isNull();

            ConverseRequest limited =
                    connection.buildRequest(
                            messages, null, setup(Map.of("max_tokens", 42L)).getParameters(), null);
            assertThat(limited.inferenceConfig().maxTokens()).isEqualTo(42);
            assertThat(limited.inferenceConfig().temperature()).isNull();
        } finally {
            connection.close();
        }
    }

    @Test
    void explicitNullOmitsOptionalInferenceParameters() {
        Map<String, Object> options = new HashMap<>();
        options.put("temperature", null);
        options.put("max_tokens", null);
        assertThat(setup(options).getParameters()).isEqualTo(Map.of("model", "test-model"));
    }

    static Stream<Arguments> invalidSetupArguments() {
        return Stream.of(
                Arguments.of("connection", " "),
                Arguments.of("model", " "),
                Arguments.of("temperature", -0.01),
                Arguments.of("temperature", 1.01),
                Arguments.of("temperature", Double.NaN),
                Arguments.of("max_tokens", 0),
                Arguments.of("max_tokens", 1.5),
                Arguments.of("max_tokens", (long) Integer.MAX_VALUE + 1),
                Arguments.of("max_token", 20),
                Arguments.of("region", "us-east-1"));
    }

    @ParameterizedTest
    @MethodSource("invalidSetupArguments")
    void rejectsInvalidSetupArguments(String key, Object value) {
        assertThatThrownBy(() -> setup(Map.of(key, value)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void yamlOptionsReachConverse(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("bedrock.yaml");
        Files.writeString(
                yaml,
                String.join(
                        "\n",
                        "chat_model_connections:",
                        "  - name: aws",
                        "    clazz: bedrock",
                        "    type: java",
                        "    region: us-west-2",
                        "    retry_mode: standard",
                        "    max_retries: '0'",
                        "chat_model_setups:",
                        "  - name: chat",
                        "    clazz: bedrock",
                        "    type: java",
                        "    connection: aws",
                        "    model: test-model",
                        "    temperature: -1",
                        "    max_tokens: '128'",
                        "    additional_kwargs:",
                        "      temperature: 0",
                        "      top_p: 0.8",
                        "      stop_sequences: [END]",
                        "      top_k: 20",
                        "      thinking: {type: enabled, budget_tokens: 64}"));
        Map<ResourceType, Map<String, Object>> resources =
                YamlLoader.buildAgents(yaml).getSharedResources();
        ResourceDescriptor connectionDescriptor =
                (ResourceDescriptor) resources.get(ResourceType.CHAT_MODEL_CONNECTION).get("aws");
        ResourceDescriptor setupDescriptor =
                (ResourceDescriptor) resources.get(ResourceType.CHAT_MODEL).get("chat");
        assertThat(connectionDescriptor.getClazz())
                .isEqualTo(BedrockConnectionConfiguration.RESOURCE_NAME);
        assertThat(setupDescriptor.getClazz()).isEqualTo(BedrockSetupConfiguration.RESOURCE_NAME);

        BedrockChatModelConnection connection =
                new BedrockChatModelConnection(connectionDescriptor, NOOP);
        try {
            BedrockChatModelSetup setup = new BedrockChatModelSetup(setupDescriptor, NOOP);
            assertThat(setup.getConnectionName()).isEqualTo("aws");
            ConverseRequest request =
                    connection.buildRequest(
                            List.of(ChatMessage.user("hello")), null, setup.getParameters(), null);
            assertThat(request.modelId()).isEqualTo(setup.getModel()).isEqualTo("test-model");
            assertThat(request.inferenceConfig().temperature()).isZero();
            assertThat(request.inferenceConfig().maxTokens()).isEqualTo(128);
            assertThat(request.inferenceConfig().topP()).isEqualTo(0.8f);
            assertThat(request.inferenceConfig().stopSequences()).containsExactly("END");
            assertThat(request.additionalModelRequestFields().asMap())
                    .containsOnlyKeys("top_k", "thinking");
            assertThat(
                            request.additionalModelRequestFields()
                                    .asMap()
                                    .get("thinking")
                                    .asMap()
                                    .get("type")
                                    .asString())
                    .isEqualTo("enabled");
        } finally {
            connection.close();
        }
    }

    @Test
    void overridesApplyToOneCallAndSdkFailurePropagatesOnce() throws Exception {
        BedrockRuntimeClient client = mock(BedrockRuntimeClient.class);
        ThrottlingException throttled = ThrottlingException.builder().message("throttled").build();
        when(client.converse(any(ConverseRequest.class))).thenThrow(throttled);
        BedrockChatModelConnection connection =
                new BedrockChatModelConnection(
                        new ResourceDescriptor(ResourceName.ChatModel.BEDROCK_CONNECTION, Map.of()),
                        NOOP,
                        client);
        ResourceContext context = TestResourceContexts.fromGetResource((name, type) -> connection);
        BedrockChatModelSetup setup =
                new BedrockChatModelSetup(
                        new ResourceDescriptor(
                                ResourceName.ChatModel.BEDROCK_SETUP,
                                Map.of(
                                        "connection",
                                        "conn",
                                        "model",
                                        "original",
                                        "temperature",
                                        1.0,
                                        "max_tokens",
                                        16,
                                        "additional_kwargs",
                                        Map.of("top_k", 20),
                                        "skills_sources",
                                        List.of())),
                        context);
        setup.open();
        Map<String, Object> overrides = new HashMap<>();
        overrides.put("model", "override");
        overrides.put("max_tokens", "32");
        overrides.put("top_k", 40);
        overrides.put("temperature", null);
        assertThatThrownBy(
                        () ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(List.of(ChatMessage.user("hello")))
                                                .modelParams(overrides)
                                                .build()))
                .isSameAs(throttled);
        ArgumentCaptor<ConverseRequest> request = ArgumentCaptor.forClass(ConverseRequest.class);
        verify(client).converse(request.capture());
        assertThat(request.getValue().modelId()).isEqualTo("override");
        assertThat(request.getValue().inferenceConfig().temperature()).isNull();
        assertThat(request.getValue().inferenceConfig().maxTokens()).isEqualTo(32);
        assertThat(
                        request.getValue()
                                .additionalModelRequestFields()
                                .asMap()
                                .get("top_k")
                                .asNumber()
                                .intValue())
                .isEqualTo(40);
        assertThat(setup.getParameters())
                .isEqualTo(
                        Map.of(
                                "model",
                                "original",
                                "temperature",
                                1.0,
                                "max_tokens",
                                16,
                                "top_k",
                                20));
    }

    @Test
    void validatesOnlyEffectiveOptionsBeforeCallingTheConnection() throws Exception {
        var connection = mock(BedrockChatModelConnection.class);
        var setup =
                new BedrockChatModelSetup(
                        new ResourceDescriptor(
                                ResourceName.ChatModel.BEDROCK_SETUP,
                                Map.of(
                                        "connection",
                                        "conn",
                                        "model",
                                        " ",
                                        "additional_kwargs",
                                        Map.of("model", "amazon.nova-lite-v1:0"))),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        assertThat(setup.getModel()).isEqualTo("amazon.nova-lite-v1:0");
        setup.open();
        assertThatThrownBy(
                        () ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(List.of())
                                                .promptArgs(null)
                                                .tools(List.of())
                                                .modelParams(Map.of("temperature", -1))
                                                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("temperature");
        assertThatThrownBy(
                        () ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(List.of())
                                                .promptArgs(null)
                                                .tools(List.of())
                                                .modelParams(Map.of("max_tokens", 0))
                                                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_tokens");
        verifyNoInteractions(connection);
        assertThatThrownBy(() -> setup(Map.of("additional_kwargs", Map.of("temperature", 2))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("temperature");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Constructor rejects a blank model instead of leaving it to the connection")
    void testBlankModelRejected(String model) {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockChatModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", model)
                        .build();

        assertThatThrownBy(() -> new BedrockChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model")
                .hasMessageContaining("must not be blank");
    }

    @Test
    void missingModelIsRejectedAtConstruction() {
        assertThat(BedrockSetupConfiguration.MODEL.isRequired()).isTrue();
        for (boolean explicitNull : new boolean[] {false, true}) {
            ResourceDescriptor.Builder builder =
                    ResourceDescriptor.Builder.newBuilder(BedrockChatModelSetup.class.getName())
                            .addInitialArgument("connection", "connection");
            if (explicitNull) {
                builder.addInitialArgument("model", null);
            }
            ResourceDescriptor descriptor = builder.build();
            assertThatThrownBy(() -> new BedrockChatModelSetup(descriptor, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("model");
        }
    }
}
