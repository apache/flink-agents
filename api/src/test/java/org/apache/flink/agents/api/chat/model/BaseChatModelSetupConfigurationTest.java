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

package org.apache.flink.agents.api.chat.model;

import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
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
        public static final ResourceOption<Double> TEMPERATURE =
                ResourceOption.builder("temperature", Double.class).defaultValue(0.5).build();

        private ProviderConfiguration(Map<String, Object> arguments) {
            super(arguments);
        }

        public static ProviderConfiguration fromArguments(Map<String, Object> arguments) {
            return new ProviderConfiguration(arguments);
        }
    }

    private static class Setup extends BaseChatModelSetup {
        Setup(Map<String, Object> arguments) {
            super(new ResourceDescriptor("test", arguments), null);
        }

        Setup(BaseChatModelSetupConfiguration configuration, ResourceContext context) {
            super(configuration, context);
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }
    }

    @Test
    void acceptsParsedProviderConfigurationAndContext() {
        ProviderConfiguration configuration =
                ProviderConfiguration.fromArguments(
                        Map.of(
                                "connection",
                                "server",
                                "model",
                                "llm",
                                "temperature",
                                0.7,
                                "tools",
                                List.of("search")));
        ResourceContext context = mock(ResourceContext.class);
        Setup setup = new Setup(configuration, context);
        assertThat(setup.getResourceContext()).isSameAs(context);
        assertThat(setup.connectionName).isEqualTo("server");
        assertThat(setup.model).isEqualTo("llm");
        assertThat(setup.toolNames).containsExactly("search");
        assertThat(configuration.get(ProviderConfiguration.TEMPERATURE)).isEqualTo(0.7);
    }

    @Test
    void setupToolsAreIndependentOfParsedConfiguration() {
        BaseChatModelSetupConfiguration configuration =
                BaseChatModelSetupConfiguration.fromArguments(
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
    void baseParsesItsSliceWithoutConsumingProviderArguments() {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("connection", "server");
        arguments.put("temperature", 0.7);
        Setup setup = new Setup(arguments);
        assertThat(setup.connectionName).isEqualTo("server");
        assertThat(setup.model).isNull();
        assertThat(setup.structuredOutputStrategy).isEqualTo(StructuredOutputStrategy.AUTO);
        assertThat(setup.toolNames).isEmpty();
        assertThat(arguments).isEqualTo(Map.of("connection", "server", "temperature", 0.7));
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
            assertThatThrownBy(() -> BaseChatModelSetupConfiguration.fromArguments(arguments))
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
        arguments.put("skills_sources", null);
        BaseChatModelSetupConfiguration configuration =
                BaseChatModelSetupConfiguration.fromArguments(arguments);
        assertThat(configuration.get(BaseChatModelSetupConfiguration.PROMPT)).isNull();
        assertThat(configuration.get(BaseChatModelSetupConfiguration.SKILLS)).isNull();
        assertThat(configuration.get(BaseChatModelSetupConfiguration.SKILLS_SOURCES)).isNull();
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
            assertThatThrownBy(() -> BaseChatModelSetupConfiguration.fromArguments(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
            assertThatThrownBy(() -> new Setup(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
        for (String key : List.of("connection", "model", "prompt", "skills_sources")) {
            Map<String, Object> arguments = new HashMap<>();
            arguments.put("connection", "server");
            arguments.put(key, 42);
            assertThatThrownBy(() -> BaseChatModelSetupConfiguration.fromArguments(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
            assertThatThrownBy(() -> new Setup(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @Test
    void configurationAndSetupRequireConnection() {
        assertThatThrownBy(() -> BaseChatModelSetupConfiguration.fromArguments(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
        assertThatThrownBy(() -> new Setup(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("connection", null);
        assertThatThrownBy(() -> BaseChatModelSetupConfiguration.fromArguments(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
        assertThatThrownBy(() -> new Setup(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
    }

    @Test
    void configurationAndSetupLeaveMissingModelToProvider() {
        Map<String, Object> arguments = new HashMap<>(Map.of("connection", "server"));
        assertThat(
                        BaseChatModelSetupConfiguration.fromArguments(arguments)
                                .get(BaseChatModelSetupConfiguration.MODEL))
                .isNull();
        assertThat(new Setup(arguments).model).isNull();
        arguments.put("model", null);
        assertThat(
                        BaseChatModelSetupConfiguration.fromArguments(arguments)
                                .get(BaseChatModelSetupConfiguration.MODEL))
                .isNull();
        assertThat(new Setup(arguments).model).isNull();
    }

    @Test
    void configurationAndSetupRejectBlankModel() {
        for (String model : List.of("", " ", "\t")) {
            Map<String, Object> arguments = Map.of("connection", "server", "model", model);
            assertThatThrownBy(() -> BaseChatModelSetupConfiguration.fromArguments(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("model must not be blank");
            assertThatThrownBy(() -> new Setup(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("model must not be blank");
        }
    }
}
