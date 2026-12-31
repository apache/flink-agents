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

package org.apache.flink.agenticstreams.integrations.chatmodels.anthropic;

import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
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

/** Tests for {@link AnthropicChatModelSetup}. */
class AnthropicChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static ResourceDescriptor.Builder base() {
        return ResourceDescriptor.Builder.newBuilder(AnthropicChatModelSetup.class.getName())
                .addInitialArgument("connection", "conn");
    }

    @Test
    @DisplayName("getParameters applies the documented defaults")
    void testGetParametersDefaults() {
        Map<String, Object> params =
                new AnthropicChatModelSetup(base().build(), NOOP).getParameters();

        assertThat(params).containsEntry("model", "claude-sonnet-4-6");
        assertThat(params)
                .containsEntry("max_tokens", 1024L)
                .containsEntry("strict_tools", false)
                .doesNotContainKeys(
                        "temperature",
                        "json_prefill",
                        "effort",
                        "stop_sequences",
                        "additional_kwargs");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "temperature",
                "top_p",
                "top_k",
                "json_prefill",
                "max_retries",
                "default_headers"
            })
    void rejectsUnknownSetupOptions(String key) {
        ResourceDescriptor input = base().addInitialArgument(key, 1).build();
        assertThatThrownBy(() -> new AnthropicChatModelSetup(input, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown resource parameter: " + key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Constructor rejects a blank model instead of defaulting it")
    void testBlankModelRejected(String model) {
        ResourceDescriptor desc = base().addInitialArgument("model", model).build();

        assertThatThrownBy(() -> new AnthropicChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model: value must not be blank");
    }

    @Test
    void nullModelUsesTheDefaultWithoutChangingTheDescriptor() {
        ResourceDescriptor input = base().addInitialArgument("model", null).build();
        assertThat(new AnthropicChatModelSetup(input, NOOP).getModel())
                .isEqualTo("claude-sonnet-4-6");
        assertThat(input.getInitialArguments()).containsEntry("model", null);
    }

    @Test
    void nullModelInAdditionalKwargsResetsTheTopLevelModelToDefault() {
        Map<String, Object> extras = Collections.singletonMap("model", null);
        ResourceDescriptor descriptor =
                base().addInitialArgument("model", "custom")
                        .addInitialArgument("additional_kwargs", extras)
                        .build();
        var setup = new AnthropicChatModelSetup(descriptor, NOOP);
        assertThat(setup.getModel()).isEqualTo("claude-sonnet-4-6");
        assertThat(setup.getParameters()).containsEntry("model", setup.getModel());
        assertThat(descriptor.getInitialArguments()).containsEntry("model", "custom");
        assertThat(extras).containsEntry("model", null);
    }

    static Stream<Arguments> invalidOptions() {
        return Stream.of(
                Arguments.of("max_tokens", null),
                Arguments.of("max_tokens", 1.75),
                Arguments.of("max_tokens", 0),
                Arguments.of("max_tokens", "9223372036854775808"),
                Arguments.of("extra_headers", Map.of("X", "a", "x", "b")),
                Arguments.of("extra_headers", Map.of("X", "a\nb")),
                Arguments.of("extra_query", Map.of("route", 1)),
                Arguments.of("timeout", -1),
                Arguments.of("timeout", 2147483648L),
                Arguments.of("effort", "maximum"),
                Arguments.of("effort", 1),
                Arguments.of("stop_sequences", "END"),
                Arguments.of("stop_sequences", List.of("END", 1)),
                Arguments.of("strict_tools", null),
                Arguments.of("strict_tools", "sometimes"));
    }

    @ParameterizedTest
    @MethodSource("invalidOptions")
    void rejectsInvalidSetupOptions(String key, Object value) {
        ResourceDescriptor input = base().addInitialArgument(key, value).build();
        assertThatThrownBy(() -> new AnthropicChatModelSetup(input, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    static Stream<Arguments> invalidOverrides() {
        return Stream.of(
                Arguments.of("model", null),
                Arguments.of("extra_headers", Map.of("X", "a", "x", "b")),
                Arguments.of("extra_headers", Map.of("X", "a\nb")),
                Arguments.of("extra_query", Map.of("route", 1)),
                Arguments.of("timeout", -1),
                Arguments.of("timeout", 2147483648L),
                Arguments.of("effort", "maximum"),
                Arguments.of("stop_sequences", "END"),
                Arguments.of("output_config", "invalid"));
    }

    @ParameterizedTest
    @MethodSource("invalidOverrides")
    void rejectsInvalidOverridesBeforeCallingTheSdk(String key, Object value) throws Exception {
        var connection = mock(AnthropicChatModelConnection.class);
        var setup =
                new AnthropicChatModelSetup(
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
                                                .modelParams(Collections.singletonMap(key, value))
                                                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
        verifyNoInteractions(connection);
    }

    @ParameterizedTest
    @MethodSource("invalidExtras")
    void rejectsInvalidAdditionalKwargs(String key, Object value) {
        var descriptor = base().addInitialArgument("additional_kwargs", Map.of(key, value)).build();
        assertThatThrownBy(() -> new AnthropicChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    static Stream<Arguments> invalidExtras() {
        return Stream.of(
                Arguments.of("max_tokens", -2),
                Arguments.of("output_config", Map.of(1, "high")),
                Arguments.of("system", "override"),
                Arguments.of("json_prefill", true));
    }

    @Test
    void flatOverridesApplyToOneRequest() throws Exception {
        var connection = mock(AnthropicChatModelConnection.class);
        var setup =
                new AnthropicChatModelSetup(
                        base().addInitialArgument("model", " ")
                                .addInitialArgument("max_tokens", 0)
                                .addInitialArgument(
                                        "additional_kwargs",
                                        Map.of(
                                                "model",
                                                "claude-opus-4-7",
                                                "max_tokens",
                                                "32",
                                                "strict_tools",
                                                true,
                                                "effort",
                                                "low",
                                                "thinking",
                                                Map.of("type", "enabled", "budget_tokens", 16)))
                                .build(),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        assertThat(setup.getModel()).isEqualTo("claude-opus-4-7");
        var initial = setup.getParameters();
        assertThat(initial)
                .containsEntry("strict_tools", true)
                .containsEntry("max_tokens", 32L)
                .doesNotContainKey("additional_kwargs");
        var messages = List.of(ChatMessage.user("hi"));
        Map<String, Object> overrides = new HashMap<>();
        overrides.put("max_tokens", "64");
        overrides.put("thinking", Map.of("type", "disabled"));
        overrides.put("effort", null);
        setup.chat(
                ChatRequest.builder()
                        .messages(messages)
                        .promptArgs(null)
                        .tools(List.of())
                        .modelParams(overrides)
                        .build());
        Map<String, Object> expected = new HashMap<>(initial);
        expected.putAll(overrides);
        expected.put("max_tokens", 64L);
        verify(connection).chat(messages, List.of(), expected);
        setup.chat(
                ChatRequest.builder().messages(messages).promptArgs(null).tools(List.of()).build());
        verify(connection).chat(messages, List.of(), initial);
    }

    private static AnthropicChatModelConnection connection() {
        return new AnthropicChatModelConnection(
                new ResourceDescriptor(
                        AnthropicChatModelConnection.class.getName(),
                        Map.of("api_key", "test-key")),
                NOOP);
    }

    @Test
    void yamlOptionsReachTheSdk() throws Exception {
        String yaml =
                String.join(
                        "\n",
                        "name: chat",
                        "clazz: anthropic",
                        "type: java",
                        "connection: conn",
                        "max_tokens: 2147483648",
                        "effort: invalid",
                        "stop_sequences: [123]",
                        "strict_tools: true",
                        "additional_kwargs:",
                        "  effort: high",
                        "  stop_sequences: [END]",
                        "  cache_control: {type: ephemeral}");
        DescriptorSpec spec =
                new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
        ResourceDescriptor input = YamlLoader.buildDescriptor(spec, ResourceType.CHAT_MODEL);
        assertThat(input.getClazz()).isEqualTo(AnthropicChatModelSetup.class.getName());
        AnthropicChatModelSetup setup = new AnthropicChatModelSetup(input, NOOP);
        AnthropicChatModelConnection connection = connection();
        try {
            MessageCreateParams params =
                    connection.buildRequest(
                            List.of(ChatMessage.user("hi")), null, setup.getParameters(), null);
            assertThat(params.maxTokens()).isEqualTo(2147483648L);
            assertThat(params.outputConfig().orElseThrow().effort())
                    .hasValue(OutputConfig.Effort.HIGH);
            assertThat(params._additionalBodyProperties()).containsKey("cache_control");
            assertThat(params.stopSequences().orElseThrow()).containsExactly("END");
            assertThat(setup.getParameters())
                    .containsEntry("effort", "high")
                    .containsEntry("strict_tools", true);
        } finally {
            connection.close();
        }
    }
}
