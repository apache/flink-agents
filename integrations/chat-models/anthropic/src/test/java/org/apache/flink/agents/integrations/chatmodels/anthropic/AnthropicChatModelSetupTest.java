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

package org.apache.flink.agents.integrations.chatmodels.anthropic;

import com.anthropic.models.messages.MessageCreateParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.yaml.YamlLoader;
import org.apache.flink.agents.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        assertThat(params).containsEntry("temperature", 0.1d);
        assertThat(params).containsEntry("max_tokens", 1024L);
        assertThat(params).containsEntry("strict_tools", false);
        // json_prefill is opt-in: it steers the model with a technique several models reject
        // outright, so a setup that does not ask for it must not send it.
        assertThat(params).containsEntry("json_prefill", false);
    }

    @Test
    @DisplayName("getParameters honors an explicit json_prefill")
    void testGetParametersHonorsExplicitJsonPrefill() {
        // Pins that the argument is read rather than the default being emitted unconditionally.
        Map<String, Object> params =
                new AnthropicChatModelSetup(
                                base().addInitialArgument("json_prefill", true).build(), NOOP)
                        .getParameters();

        assertThat(params).containsEntry("json_prefill", true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Constructor rejects a blank model instead of defaulting it")
    void testBlankModelRejected(String model) {
        ResourceDescriptor desc = base().addInitialArgument("model", model).build();

        assertThatThrownBy(() -> new AnthropicChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Chat model setup model must not be blank.");
    }

    @Test
    void nullModelUsesTheDefaultWithoutChangingTheDescriptor() {
        ResourceDescriptor input = base().addInitialArgument("model", null).build();
        assertThat(new AnthropicChatModelSetup(input, NOOP).getModel())
                .isEqualTo("claude-sonnet-4-6");
        assertThat(input.getInitialArguments()).containsEntry("model", null);
    }

    static Stream<Arguments> invalidOptions() {
        return Stream.of(
                Arguments.of("model", 42),
                Arguments.of("max_tokens", null),
                Arguments.of("max_tokens", 1.75),
                Arguments.of("max_tokens", 0),
                Arguments.of("max_tokens", "9223372036854775808"),
                Arguments.of("temperature", null),
                Arguments.of("temperature", Double.NaN),
                Arguments.of("temperature", -0.1),
                Arguments.of("temperature", 1.1),
                Arguments.of("strict_tools", null),
                Arguments.of("strict_tools", "sometimes"),
                Arguments.of("json_prefill", null),
                Arguments.of("json_prefill", "sometimes"),
                Arguments.of("additional_kwargs", null),
                Arguments.of("additional_kwargs", "top_p"),
                Arguments.of("additional_kwargs", Map.of(42, "value")),
                Arguments.of("additional_kwargs", Map.of("max_tokens", -2)),
                Arguments.of("additional_kwargs", Map.of("temperature", 1.1)),
                Arguments.of("additional_kwargs", Map.of("model", "shadow")));
    }

    @ParameterizedTest
    @MethodSource("invalidOptions")
    void rejectsInvalidSetupOptions(String key, Object value) {
        ResourceDescriptor input = base().addInitialArgument(key, value).build();
        assertThatThrownBy(() -> new AnthropicChatModelSetup(input, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @ParameterizedTest
    @MethodSource("invalidOptions")
    void rejectsInvalidOverridesBeforeCallingTheSdk(String key, Object value) {
        AnthropicChatModelSetup setup = new AnthropicChatModelSetup(base().build(), NOOP);
        Map<String, Object> parameters = setup.getParameters();
        parameters.put(key, value);
        AnthropicChatModelConnection connection = connection();
        try {
            assertThatThrownBy(
                            () ->
                                    connection.buildRequest(
                                            List.of(ChatMessage.user("hi")),
                                            null,
                                            parameters,
                                            null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        } finally {
            connection.close();
        }
    }

    private static AnthropicChatModelConnection connection() {
        return new AnthropicChatModelConnection(
                new ResourceDescriptor(
                        AnthropicChatModelConnection.class.getName(),
                        Map.of("api_key", "test-key")),
                NOOP);
    }

    @Test
    void rejectsConnectionOptionsOnSetup() {
        rejectsInvalidSetupOptions("max_retries", 2);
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
                        "temperature: 0",
                        "json_prefill: true",
                        "strict_tools: true",
                        "additional_kwargs:",
                        "  stop_sequences: [END]");
        DescriptorSpec spec =
                new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
        ResourceDescriptor input = YamlLoader.buildDescriptor(spec, ResourceType.CHAT_MODEL);
        assertThat(input.getClazz()).isEqualTo(AnthropicChatModelSetup.class.getName());
        AnthropicChatModelSetup setup = new AnthropicChatModelSetup(input, NOOP);
        AnthropicChatModelConnection connection = connection();
        try {
            MessageCreateParams params =
                    connection.buildRequest(
                                    List.of(ChatMessage.user("hi")),
                                    null,
                                    setup.getParameters(),
                                    null)
                            .params;
            assertThat(params.maxTokens()).isEqualTo(2147483648L);
            assertThat(params.temperature()).hasValue(0.0);
            assertThat(params.stopSequences().orElseThrow()).containsExactly("END");
            assertThat(setup.getParameters())
                    .containsEntry("json_prefill", true)
                    .containsEntry("strict_tools", true);
        } finally {
            connection.close();
        }
    }

    @Test
    void stopSequencesAreIsolatedAcrossRequests() {
        List<String> stops = new ArrayList<>(List.of("END"));
        ResourceDescriptor input =
                base().addInitialArgument("additional_kwargs", Map.of("stop_sequences", stops))
                        .build();
        AnthropicChatModelSetup setup = new AnthropicChatModelSetup(input, NOOP);
        stops.clear();
        Map<?, ?> extra = (Map<?, ?>) setup.getParameters().get("additional_kwargs");
        assertThat(extra.get("stop_sequences")).isEqualTo(List.of("END"));
        ((List<?>) extra.get("stop_sequences")).clear();
        assertThat(setup.getParameters())
                .containsEntry("additional_kwargs", Map.of("stop_sequences", List.of("END")));
    }
}
