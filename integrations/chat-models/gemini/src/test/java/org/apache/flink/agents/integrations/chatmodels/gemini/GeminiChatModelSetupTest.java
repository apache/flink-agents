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

package org.apache.flink.agents.integrations.chatmodels.gemini;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.genai.types.GenerateContentConfig;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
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
    @DisplayName("The setup defaults the model and output limit but leaves sampling to Gemini")
    void testGetParametersDefaults() {
        GeminiChatModelSetup setup = new GeminiChatModelSetup(base().build(), NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params).containsEntry("model", "gemini-3.1-pro-preview");
        assertThat(params).doesNotContainKeys("temperature", "additional_kwargs");
        assertThat(params).containsEntry("max_output_tokens", 1024L);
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
    void stopSequencesAreIsolatedFromTheDescriptorAndEachRequest() {
        List<String> stops = new ArrayList<>(List.of("END"));
        GeminiChatModelSetup setup =
                new GeminiChatModelSetup(
                        base().addInitialArgument(
                                        "additional_kwargs", Map.of("stop_sequences", stops))
                                .build(),
                        NOOP);
        stops.add("CHANGED");
        Map<?, ?> first = (Map<?, ?>) setup.getParameters().get("additional_kwargs");
        assertThat(first.get("stop_sequences")).isEqualTo(List.of("END"));
        ((List<?>) first.get("stop_sequences")).clear();
        assertThat(setup.getParameters())
                .containsEntry("additional_kwargs", Map.of("stop_sequences", List.of("END")));
    }

    @Test
    void rejectsNonStringModelBeforeConversion() {
        ResourceDescriptor descriptor = base().addInitialArgument("model", 123).build();
        assertThatThrownBy(() -> new GeminiChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
    }

    @Test
    void explicitNullModelUsesTheSetupDefault() {
        ResourceDescriptor descriptor = base().addInitialArgument("model", null).build();
        GeminiChatModelSetup setup = new GeminiChatModelSetup(descriptor, NOOP);
        assertThat(setup.getModel()).isEqualTo("gemini-3.1-pro-preview");
        assertThat(setup.getParameters()).containsEntry("model", setup.getModel());
        assertThat(descriptor.getInitialArguments()).containsEntry("model", null);
    }

    static Stream<Arguments> invalidGenerationParameters() {
        return Stream.of(
                Arguments.of("temperature", -0.1),
                Arguments.of("temperature", 2.5),
                Arguments.of("temperature", Double.NaN),
                Arguments.of("temperature", Double.POSITIVE_INFINITY),
                Arguments.of("max_output_tokens", 0),
                Arguments.of("max_output_tokens", 1.5),
                Arguments.of("max_output_tokens", (long) Integer.MAX_VALUE + 1),
                Arguments.of("additional_kwargs", "top_p"),
                Arguments.of("additional_kwargs", Map.of(1, "bad key")));
    }

    @ParameterizedTest
    @MethodSource("invalidGenerationParameters")
    void rejectsInvalidSetupValues(String key, Object value) {
        ResourceDescriptor descriptor = base().addInitialArgument(key, value).build();
        assertThatThrownBy(() -> new GeminiChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @ParameterizedTest
    @MethodSource("invalidGenerationParameters")
    void rejectsInvalidOverridesBeforeSendingTheRequest(String key, Object value) {
        GeminiChatModelConnection connection = connection();
        try {
            assertThatThrownBy(
                            () ->
                                    connection.buildConfig(
                                            List.of(ChatMessage.user("hello")),
                                            null,
                                            Map.of(key, value),
                                            null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        } finally {
            connection.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"api_key", "max_tokens"})
    void rejectsMisplacedAndUnknownSetupOptions(String key) {
        ResourceDescriptor descriptor = base().addInitialArgument(key, "unused").build();
        assertThatThrownBy(() -> new GeminiChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"max_output_tokens", "additional_kwargs"})
    void defaultedOptionsRejectExplicitNullAtSetup(String key) {
        ResourceDescriptor descriptor = base().addInitialArgument(key, null).build();
        assertThatThrownBy(() -> new GeminiChatModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void nullOverridesClearConfiguredValuesForOneRequest() {
        GeminiChatModelSetup setup =
                new GeminiChatModelSetup(
                        base().addInitialArgument("temperature", 2)
                                .addInitialArgument("additional_kwargs", Map.of("top_p", 0.75))
                                .build(),
                        NOOP);
        Map<String, Object> args = setup.getParameters();
        args.put("temperature", null);
        args.put("max_output_tokens", null);
        args.put("additional_kwargs", null);
        GeminiChatModelConnection connection = connection();
        try {
            List<ChatMessage> messages = List.of(ChatMessage.user("hello"));
            GenerateContentConfig cleared = connection.buildConfig(messages, null, args, null);
            assertThat(cleared.temperature()).isEmpty();
            assertThat(cleared.maxOutputTokens()).isEmpty();
            assertThat(cleared.topP()).isEmpty();
            GenerateContentConfig original =
                    connection.buildConfig(messages, null, setup.getParameters(), null);
            assertThat(original.temperature()).hasValue(2f);
            assertThat(original.maxOutputTokens()).hasValue(1024);
            assertThat(original.topP()).hasValue(0.75f);
        } finally {
            connection.close();
        }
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
                .hasMessage("Chat model setup model must not be blank.");
    }

    @Test
    @DisplayName("Extends BaseChatModelSetup")
    void testInheritance() {
        assertThat(new GeminiChatModelSetup(base().build(), NOOP))
                .isInstanceOf(BaseChatModelSetup.class);
    }
}
