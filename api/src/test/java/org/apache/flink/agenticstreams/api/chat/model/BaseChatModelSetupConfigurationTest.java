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

package org.apache.flink.agenticstreams.api.chat.model;

import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** Tests for shared setup option parsing and provider extension. */
class BaseChatModelSetupConfigurationTest {
    public static class ProviderConfiguration extends BaseChatModelSetupConfiguration {
        public static final String RESOURCE_NAME = "test-setup";
        public static final ResourceOption<String> MODEL =
                ResourceOption.builder("model", String.class).defaultValue("default").build();
        public static final ResourceOption<Double> TEMPERATURE =
                ResourceOption.builder("temperature", Double.class).defaultValue(0.5).build();

        private ProviderConfiguration(Map<String, Object> arguments) {
            super(arguments, List.of(MODEL, TEMPERATURE));
        }

        public static ProviderConfiguration fromArguments(Map<String, Object> arguments) {
            return new ProviderConfiguration(arguments);
        }
    }

    private static class Setup extends BaseChatModelSetup {
        Setup(Map<String, Object> arguments) {
            this(new ResourceDescriptor("test", arguments));
        }

        private Setup(ResourceDescriptor descriptor) {
            this(
                    descriptor,
                    ProviderConfiguration.fromArguments(configurationArguments(descriptor)));
        }

        private Setup(ResourceDescriptor descriptor, ProviderConfiguration configuration) {
            super(descriptor, null, configuration);
            model = configuration.get(ProviderConfiguration.MODEL);
        }

        Setup(BaseChatModelSetupConfiguration configuration, ResourceContext context) {
            super(new ResourceDescriptor("test", Map.of()), context, configuration);
        }
    }

    @Test
    void separatesSetupOptionsFromFlatOverrides() {
        Map<String, Object> extras = Map.of("temperature", "0.7", "seed", 7);
        var config =
                ProviderConfiguration.fromArguments(
                        Map.of(
                                "connection",
                                "server",
                                "temperature",
                                "bad",
                                "additional_kwargs",
                                extras));
        assertThat(config.get(ProviderConfiguration.TEMPERATURE)).isEqualTo(0.7);
        assertThat(config.get(ProviderConfiguration.ADDITIONAL_KWARGS))
                .isEqualTo(Map.of("seed", 7));
        assertThat(extras).containsEntry("temperature", "0.7");
        assertThat(config.parseParameters(Map.of("seed", 8))).isEqualTo(Map.of("seed", 8));
        assertThat(config.parseParameters(Map.of("temperature", "0")))
                .containsEntry("temperature", 0.0);
        assertThatThrownBy(
                        () -> config.parseParameters(Collections.singletonMap("temperature", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("temperature");
    }

    @Test
    void sharedConfigurationValidatesExtrasAndOverridesWithoutNamedOptions() {
        Map<String, Object> arguments =
                Map.of("connection", "server", "additional_kwargs", Map.of("messages", List.of()));
        assertThatThrownBy(() -> new BaseChatModelSetupConfiguration(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("messages");

        var config =
                new BaseChatModelSetupConfiguration(
                        Map.of("connection", "server", "additional_kwargs", Map.of("seed", 7)));
        assertThat(config.modelParameters()).isEqualTo(Map.of("seed", 7));
        assertThatThrownBy(() -> config.parseParameters(Map.of("additional_kwargs", Map.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("additional_kwargs");
    }

    @Test
    void returnsFreshParametersForEachCall() {
        Map<String, Object> extras = new HashMap<>(Map.of("seed", 7));
        var config =
                ProviderConfiguration.fromArguments(
                        Map.of("connection", "server", "additional_kwargs", extras));
        var setup = new Setup(config, null);
        extras.clear();
        setup.getParameters().clear();
        assertThat(setup.getParameters())
                .isEqualTo(Map.of("model", "default", "temperature", 0.5, "seed", 7));
    }

    @Test
    void rejectsNumericModelAtSetupAndPerCall() {
        assertThatThrownBy(
                        () ->
                                ProviderConfiguration.fromArguments(
                                        Map.of("connection", "server", "model", 42)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model: expected a string");
        var config =
                ProviderConfiguration.fromArguments(Map.of("connection", "server", "model", "42"));
        assertThatThrownBy(() -> config.parseParameters(Map.of("model", 7)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model: expected a string");
    }

    @Test
    void validatesOnlyTheEffectiveModelAfterMergingExtras() {
        Map<String, Object> arguments = new HashMap<>(Map.of("connection", "server", "model", 42));
        arguments.put("additional_kwargs", Map.of("model", "0042"));
        var config = ProviderConfiguration.fromArguments(arguments);
        assertThat(config.get(ProviderConfiguration.MODEL)).isEqualTo("0042");

        arguments.put("model", "valid");
        arguments.put("additional_kwargs", Map.of("model", 42));
        assertThatThrownBy(() -> ProviderConfiguration.fromArguments(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model: expected a string");
    }

    @Test
    void rejectsInvalidAdditionalKwargs() {
        for (Object extras :
                Arrays.asList(
                        null, "bad", Map.of(1, "value"), Map.of("additional_kwargs", Map.of()))) {
            Map<String, Object> args = new HashMap<>(Map.of("connection", "server"));
            args.put("additional_kwargs", extras);
            assertThatThrownBy(() -> ProviderConfiguration.fromArguments(args))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("additional_kwargs");
        }
    }

    @Test
    void rejectsAdditionalKwargsAtCallTime() {
        var config = ProviderConfiguration.fromArguments(Map.of("connection", "server"));
        var setup = new Setup(config, null);
        setup.connection = mock(BaseChatModelConnection.class);
        for (Object extras : Arrays.asList(null, Map.of(), Map.of("seed", 7))) {
            Map<String, Object> overrides = Collections.singletonMap("additional_kwargs", extras);
            assertThatThrownBy(
                            () ->
                                    setup.chat(
                                            ChatRequest.builder()
                                                    .messages(List.of())
                                                    .promptArgs(null)
                                                    .tools(List.of())
                                                    .modelParams(overrides)
                                                    .build()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("additional_kwargs");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"messages", "tools", "output_schema"})
    void rejectsChatArgumentsInExtrasAndOverrides(String key) {
        Map<String, Object> params = Collections.singletonMap(key, null);
        Map<String, Object> arguments = Map.of("connection", "server", "additional_kwargs", params);
        assertThatThrownBy(() -> ProviderConfiguration.fromArguments(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);

        var config = ProviderConfiguration.fromArguments(Map.of("connection", "server"));
        assertThatThrownBy(() -> config.parseParameters(params))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void acceptsParsedProviderConfigurationAndContext() {
        ProviderConfiguration configuration =
                ProviderConfiguration.fromArguments(
                        Map.of(
                                "connection",
                                "server",
                                "temperature",
                                0.7,
                                "tools",
                                List.of("search")));
        ResourceContext context = mock(ResourceContext.class);
        Setup setup = new Setup(configuration, context);
        assertThat(setup.getResourceContext()).isSameAs(context);
        assertThat(setup.connectionName).isEqualTo("server");
        assertThat(setup.toolNames).containsExactly("search");
        assertThat(configuration.get(ProviderConfiguration.TEMPERATURE)).isEqualTo(0.7);
    }

    @Test
    void setupToolsAreIndependentOfParsedConfiguration() {
        BaseChatModelSetupConfiguration configuration =
                new BaseChatModelSetupConfiguration(
                        Map.of(
                                "connection",
                                "server",
                                "tools",
                                new ArrayList<>(List.of("search"))));
        Setup first = new Setup(configuration, null);
        Setup second = new Setup(configuration, null);
        first.toolNames.add("other");
        assertThat(configuration.get(BaseChatModelSetupConfiguration.TOOLS))
                .containsExactly("search");
        assertThat(second.toolNames).containsExactly("search");
    }

    @Test
    void setupInstancesDoNotShareDefaultTools() {
        Setup first = new Setup(Map.of("connection", "server"));
        Setup second = new Setup(Map.of("connection", "server"));
        first.toolNames.add("one");
        assertThat(second.toolNames).isEmpty();
    }

    @Test
    void nonNullDefaultsRejectExplicitNullWhileNullableOptionsAcceptIt() {
        for (String key :
                List.of(
                        "tools",
                        "subagents",
                        "allowed_commands",
                        "allowed_script_dirs",
                        "structured_output_strategy")) {
            Map<String, Object> arguments = new HashMap<>();
            arguments.put("connection", "server");
            arguments.put(key, null);
            assertThatThrownBy(() -> new BaseChatModelSetupConfiguration(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
            assertThatThrownBy(() -> new Setup(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
            assertThat(arguments).containsEntry(key, null);
        }
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("connection", "server");
        arguments.put("prompt", null);
        arguments.put("skills", null);
        BaseChatModelSetupConfiguration configuration =
                new BaseChatModelSetupConfiguration(arguments);
        assertThat(configuration.get(BaseChatModelSetupConfiguration.PROMPT)).isNull();
        assertThat(configuration.get(BaseChatModelSetupConfiguration.SKILLS)).isNull();
        Setup setup = new Setup(arguments);
        assertThat(setup.prompt).isNull();
        assertThat(setup.skills).isNull();
    }

    @Test
    void invalidCommonArgumentsFailBeforeOpen() {
        for (String key :
                List.of(
                        "tools",
                        "subagents",
                        "skills",
                        "allowed_commands",
                        "allowed_script_dirs")) {
            Map<String, Object> arguments = Map.of("connection", "server", key, List.of(42));
            assertThatThrownBy(() -> new BaseChatModelSetupConfiguration(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
            assertThatThrownBy(() -> new Setup(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
        for (String key : List.of("connection", "prompt")) {
            Map<String, Object> arguments = new HashMap<>();
            arguments.put("connection", "server");
            arguments.put(key, 42);
            assertThatThrownBy(() -> new BaseChatModelSetupConfiguration(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
            assertThatThrownBy(() -> new Setup(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @Test
    void invalidSkillSourcesFailAtSetupConstruction() {
        for (Object invalid :
                List.of(
                        42,
                        List.of(42),
                        List.of(Map.of("scheme", 42)),
                        List.of(Map.of("scheme", "local", "params", Map.of("path", 42))))) {
            Map<String, Object> arguments =
                    Map.of("connection", "server", "skills_sources", invalid);
            assertThatThrownBy(() -> new Setup(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("skills_sources");
        }
    }

    @Test
    void configurationAndSetupRequireConnection() {
        assertThatThrownBy(() -> new BaseChatModelSetupConfiguration(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
        assertThatThrownBy(() -> new Setup(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("connection", null);
        assertThatThrownBy(() -> new BaseChatModelSetupConfiguration(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
        assertThatThrownBy(() -> new Setup(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
    }

    @Test
    void providerConfigurationAppliesModelDefaults() {
        Map<String, Object> arguments = new HashMap<>(Map.of("connection", "server"));
        assertThat(new Setup(arguments).getModel()).isEqualTo("default");
        arguments.put("model", null);
        assertThat(new Setup(arguments).getModel()).isEqualTo("default");
        arguments.put("model", "llm");
        assertThat(new Setup(arguments).getModel()).isEqualTo("llm");
        assertThatThrownBy(() -> new BaseChatModelSetupConfiguration(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
        arguments.put("model", 42);
        assertThatThrownBy(() -> new Setup(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t"})
    void configurationAndSetupRejectBlankConnection(String blank) {
        Map<String, Object> arguments = Map.of("connection", blank);
        assertThatThrownBy(() -> new BaseChatModelSetupConfiguration(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection: value must not be blank");
        assertThatThrownBy(() -> new Setup(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection: value must not be blank");
    }
}
