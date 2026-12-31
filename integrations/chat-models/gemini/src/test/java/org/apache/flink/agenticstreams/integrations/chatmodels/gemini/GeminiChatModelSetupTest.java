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

package org.apache.flink.agenticstreams.integrations.chatmodels.gemini;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.genai.types.GenerateContentConfig;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Tests for {@link GeminiChatModelSetup}. */
class GeminiChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static GeminiChatModelConnection connection() {
        return new GeminiChatModelConnection(
                new ResourceDescriptor(
                        GeminiChatModelConnection.class.getName(), Map.of("api_key", "test-key")),
                NOOP);
    }

    private static ResourceDescriptor.Builder base() {
        return ResourceDescriptor.Builder.newBuilder(GeminiChatModelSetup.class.getName())
                .addInitialArgument("connection", "conn");
    }

    @Test
    @DisplayName("The setup defaults the model but leaves sampling and the output limit to Gemini")
    void testGetParametersDefaults() {
        GeminiChatModelSetup setup = new GeminiChatModelSetup(base().build(), NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params).containsEntry("model", "gemini-3.1-pro-preview");
        assertThat(params)
                .doesNotContainKeys("temperature", "max_output_tokens", "additional_kwargs");
    }

    @Test
    @DisplayName("A default setup sends no output limit, which image models do not support")
    void testDefaultSetupSendsNoOutputLimit() {
        GeminiChatModelSetup setup = new GeminiChatModelSetup(base().build(), NOOP);
        GeminiChatModelConnection connection = connection();
        try {
            GenerateContentConfig config =
                    connection.buildConfig(
                            List.of(ChatMessage.user("hello")), null, setup.getParameters(), null);
            assertThat(config.maxOutputTokens()).isEmpty();
        } finally {
            connection.close();
        }
    }

    @Test
    @DisplayName("getParameters honors custom model, temperature and max output tokens")
    void testGetParametersCustom() {
        ResourceDescriptor desc =
                base().addInitialArgument("model", "gemini-3-flash-preview")
                        .addInitialArgument("temperature", 0.7)
                        .addInitialArgument("max_output_tokens", 4096)
                        .build();
        GeminiChatModelSetup setup = new GeminiChatModelSetup(desc, NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params).containsEntry("model", "gemini-3-flash-preview");
        assertThat(params).containsEntry("temperature", 0.7);
        assertThat(params).containsEntry("max_output_tokens", 4096L);
    }

    @Test
    void additionalKwargsOverrideDeclaredOptionsBeforeValidation() {
        var setup =
                new GeminiChatModelSetup(
                        base().addInitialArgument("model", " ")
                                .addInitialArgument("temperature", -1)
                                .addInitialArgument(
                                        "additional_kwargs",
                                        Map.of(
                                                "model",
                                                "gemini-2.5-flash",
                                                "temperature",
                                                "0.5",
                                                "max_output_tokens",
                                                "32"))
                                .build(),
                        NOOP);
        assertThat(setup.getModel()).isEqualTo("gemini-2.5-flash");
        assertThat(setup.getParameters())
                .isEqualTo(
                        Map.of(
                                "model",
                                "gemini-2.5-flash",
                                "temperature",
                                0.5,
                                "max_output_tokens",
                                32L));
        assertThatThrownBy(
                        () ->
                                new GeminiChatModelSetup(
                                        base().addInitialArgument(
                                                        "additional_kwargs",
                                                        Map.of("temperature", 3))
                                                .build(),
                                        NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("temperature");
    }

    @Test
    void explicitNullModelUsesTheSetupDefault() {
        ResourceDescriptor descriptor = base().addInitialArgument("model", null).build();
        GeminiChatModelSetup setup = new GeminiChatModelSetup(descriptor, NOOP);
        assertThat(setup.getModel()).isEqualTo("gemini-3.1-pro-preview");
        assertThat(setup.getParameters()).containsEntry("model", setup.getModel());
        assertThat(descriptor.getInitialArguments()).containsEntry("model", null);
    }

    @Test
    void nullModelInAdditionalKwargsResetsTheTopLevelModelToDefault() {
        Map<String, Object> extras = Collections.singletonMap("model", null);
        ResourceDescriptor descriptor =
                base().addInitialArgument("model", "custom")
                        .addInitialArgument("additional_kwargs", extras)
                        .build();
        var setup = new GeminiChatModelSetup(descriptor, NOOP);
        assertThat(setup.getModel()).isEqualTo("gemini-3.1-pro-preview");
        assertThat(setup.getParameters()).containsEntry("model", setup.getModel());
        assertThat(descriptor.getInitialArguments()).containsEntry("model", "custom");
        assertThat(extras).containsEntry("model", null);
    }

    static Stream<Arguments> invalidGenerationParameters() {
        return Stream.of(
                Arguments.of("temperature", -0.1),
                Arguments.of("temperature", 2.5),
                Arguments.of("temperature", Double.NaN),
                Arguments.of("temperature", Double.POSITIVE_INFINITY),
                Arguments.of("max_output_tokens", 0),
                Arguments.of("max_output_tokens", 1.5),
                Arguments.of("max_output_tokens", (long) Integer.MAX_VALUE + 1));
    }

    @ParameterizedTest
    @MethodSource("invalidGenerationParameters")
    void rejectsInvalidSetupValues(String key, Object value) {
        ResourceDescriptor descriptor = base().addInitialArgument(key, value).build();
        assertThatThrownBy(() -> new GeminiChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void rejectsInvalidOverridesBeforeSendingTheRequest() throws Exception {
        var connection = mock(GeminiChatModelConnection.class);
        var setup =
                new GeminiChatModelSetup(
                        base().build(),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        assertThatThrownBy(
                        () ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(List.of())
                                                .promptArgs(null)
                                                .tools(List.of())
                                                .modelParams(Map.of("temperature", 2.5))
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
                                                .modelParams(Map.of("max_output_tokens", 0))
                                                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_output_tokens");
        verifyNoInteractions(connection);
    }

    @ParameterizedTest
    @ValueSource(strings = {"api_key", "max_tokens"})
    void rejectsMisplacedAndUnknownSetupOptions(String key) {
        ResourceDescriptor descriptor = base().addInitialArgument(key, "unused").build();
        assertThatThrownBy(() -> new GeminiChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void defaultedOptionsRejectExplicitNullAtSetup() {
        ResourceDescriptor descriptor =
                base().addInitialArgument("additional_kwargs", null).build();
        assertThatThrownBy(() -> new GeminiChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("additional_kwargs");
    }

    @Test
    void explicitNullOutputLimitLeavesItToTheModel() {
        ResourceDescriptor descriptor =
                base().addInitialArgument("max_output_tokens", null).build();
        assertThat(new GeminiChatModelSetup(descriptor, NOOP).getParameters())
                .doesNotContainKey("max_output_tokens");
    }

    @Test
    @DisplayName("A null override clears a configured output limit for one request")
    void nullOverrideClearsOutputLimit() throws Exception {
        var connection = mock(GeminiChatModelConnection.class);
        var setup =
                new GeminiChatModelSetup(
                        base().addInitialArgument("max_output_tokens", 2048).build(),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        var messages = List.of(ChatMessage.user("hello"));
        setup.chat(
                ChatRequest.builder()
                        .messages(messages)
                        .promptArgs(null)
                        .tools(List.of())
                        .modelParams(Collections.singletonMap("max_output_tokens", null))
                        .build());
        Map<String, Object> expected = setup.getParameters();
        expected.put("max_output_tokens", null);
        verify(connection).chat(messages, List.of(), expected);

        GeminiChatModelConnection real = connection();
        try {
            assertThat(real.buildConfig(messages, null, expected, null).maxOutputTokens())
                    .isEmpty();
            assertThat(
                            real.buildConfig(messages, null, setup.getParameters(), null)
                                    .maxOutputTokens())
                    .hasValue(2048);
        } finally {
            real.close();
        }
    }

    @Test
    void flatOverridesApplyToOneRequest() throws Exception {
        var connection = mock(GeminiChatModelConnection.class);
        var setup =
                new GeminiChatModelSetup(
                        base().addInitialArgument("temperature", 2)
                                .addInitialArgument(
                                        "additional_kwargs", Map.of("top_p", 0.75, "top_k", 20))
                                .build(),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        var messages = List.of(ChatMessage.user("hello"));
        Map<String, Object> initial = setup.getParameters();
        Map<String, Object> args = new HashMap<>();
        args.put("temperature", null);
        args.put("max_output_tokens", "42");
        args.put("top_p", null);
        setup.chat(
                ChatRequest.builder()
                        .messages(messages)
                        .promptArgs(null)
                        .tools(List.of())
                        .modelParams(args)
                        .build());
        Map<String, Object> expected = setup.getParameters();
        expected.putAll(args);
        expected.put("max_output_tokens", 42L);
        verify(connection).chat(messages, List.of(), expected);
        setup.chat(
                ChatRequest.builder().messages(messages).promptArgs(null).tools(List.of()).build());
        verify(connection).chat(messages, List.of(), initial);
    }

    @Test
    void yamlOptionsReachSdkWithoutNarrowingTheOutputLimit() throws Exception {
        String yaml =
                String.join(
                        "\n",
                        "name: chat",
                        "clazz: gemini",
                        "type: java",
                        "connection: conn",
                        "temperature: 0",
                        "max_output_tokens: 2147483647",
                        "additional_kwargs:",
                        "  top_k: 20",
                        "  stop_sequences: [END]");
        DescriptorSpec spec =
                new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
        ResourceDescriptor descriptor = YamlLoader.buildDescriptor(spec, ResourceType.CHAT_MODEL);
        assertThat(descriptor.getClazz()).isEqualTo(GeminiChatModelSetup.class.getName());
        GeminiChatModelSetup setup = new GeminiChatModelSetup(descriptor, NOOP);
        GeminiChatModelConnection connection = connection();
        try {
            GenerateContentConfig config =
                    connection.buildConfig(
                            List.of(ChatMessage.user("hello")), null, setup.getParameters(), null);
            assertThat(config.temperature()).hasValue(0f);
            assertThat(config.maxOutputTokens()).hasValue(Integer.MAX_VALUE);
            assertThat(config.topK()).hasValue(20f);
            assertThat(config.stopSequences().orElseThrow()).containsExactly("END");
        } finally {
            connection.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Constructor rejects a blank model instead of defaulting it")
    void testBlankModelRejected(String model) {
        ResourceDescriptor desc = base().addInitialArgument("model", model).build();

        assertThatThrownBy(() -> new GeminiChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model: value must not be blank");
    }

    @Test
    @DisplayName("Extends BaseChatModelSetup")
    void testInheritance() {
        assertThat(new GeminiChatModelSetup(base().build(), NOOP))
                .isInstanceOf(BaseChatModelSetup.class);
    }
}
