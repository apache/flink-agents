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

package org.apache.flink.agents.integrations.chatmodels.ollama;

import io.github.ollama4j.utils.Utils;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Tests for {@link OllamaChatModelSetup}. */
class OllamaChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    @Test
    void separatesInternalSkillSourcesFromProviderOptions() {
        SkillSourceSpec source = new SkillSourceSpec("local", Map.of("path", "/skills"));
        Map<String, Object> arguments =
                Map.of("connection", "server", "model", "llm", "skills_sources", List.of(source));
        assertThatThrownBy(() -> OllamaSetupConfiguration.fromArguments(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("skills_sources");

        ResourceDescriptor descriptor = new ResourceDescriptor("test", arguments);
        OllamaChatModelSetup setup = new OllamaChatModelSetup(descriptor, NOOP);
        assertThat(setup.getParameters()).doesNotContainKey("skills_sources");
        assertThat(descriptor.getInitialArguments())
                .containsEntry("skills_sources", List.of(source));

        ResourceDescriptor invalid =
                new ResourceDescriptor(
                        "test",
                        Map.of(
                                "connection",
                                "server",
                                "model",
                                "llm",
                                "skills_sources",
                                List.of(42)));
        assertThatThrownBy(() -> new OllamaChatModelSetup(invalid, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("skills_sources[0]");
    }

    private static OllamaChatModelSetup openedSetup(
            OllamaChatModelConnection connection, Map<String, Object> extras) throws Exception {
        var descriptor =
                ResourceDescriptor.Builder.newBuilder(OllamaChatModelSetup.class.getName())
                        .addInitialArgument("connection", "server")
                        .addInitialArgument("model", "llm")
                        .addInitialArgument("temperature", 0.1)
                        .addInitialArgument("additional_kwargs", extras)
                        .build();
        var setup =
                new OllamaChatModelSetup(
                        descriptor,
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        return setup;
    }

    @Test
    void chatOverridesAreScopedToOneCall() throws Exception {
        var connection = mock(OllamaChatModelConnection.class);
        var setup =
                openedSetup(
                        connection, Map.of("temperature", 0.4, "seed", 7, "extra", Map.of("a", 1)));
        List<ChatMessage> messages = List.of(ChatMessage.user("hi"));
        Map<String, Object> initial = setup.getParameters();
        Map<String, Object> overrides = new HashMap<>();
        overrides.put("temperature", null);
        overrides.put("num_ctx", "4096");
        overrides.put("extract_reasoning", "false");
        overrides.put("extra", Map.of("b", 2));
        setup.chat(messages, Map.of(), overrides);

        Map<String, Object> expected = new HashMap<>(initial);
        expected.putAll(overrides);
        expected.put("num_ctx", 4096);
        expected.put("extract_reasoning", false);
        verify(connection).chat(messages, List.of(), expected);
        assertThat(overrides).containsEntry("num_ctx", "4096");
        setup.chat(messages, List.of(), Map.of(), null);
        verify(connection).chat(messages, List.of(), initial);
    }

    @Test
    void invalidCallOptionsNeverReachTheConnection() throws Exception {
        var connection = mock(OllamaChatModelConnection.class);
        var setup = openedSetup(connection, Map.of());
        for (Map<String, Object> invalid :
                List.<Map<String, Object>>of(
                        Map.of("temperature", -1),
                        Map.of("num_ctx", 1.5),
                        Map.of("think", "invalid"),
                        Map.of("keep_alive", true),
                        Map.of("extract_reasoning", "invalid"),
                        Map.of("additional_kwargs", Map.of()),
                        Map.of("additional_kwargs", Map.of("seed", 2)),
                        Collections.singletonMap("model", null),
                        Map.of("model", ""),
                        Map.of("model", " \t"),
                        Collections.singletonMap("extract_reasoning", null),
                        Collections.singletonMap("additional_kwargs", null))) {
            assertThatThrownBy(() -> setup.chat(List.of(), List.of(), invalid, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(invalid.keySet().iterator().next());
        }
        verifyNoInteractions(connection);
    }

    @Test
    void defaultsPreserveModelAndOmitUnsetParameters() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(OllamaChatModelSetup.class.getName())
                        .addInitialArgument("connection", "dummy-connection")
                        .addInitialArgument("model", "qwen3:4b")
                        .build();
        OllamaChatModelSetup setup = new OllamaChatModelSetup(desc, NOOP);

        assertThat(setup.getModel()).isEqualTo("qwen3:4b");
        assertThat(setup.getParameters())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("model", "qwen3:4b", "extract_reasoning", true));
    }

    @Test
    void parsesCommonAndProviderOptionsAndBuildsSdkRequest() {
        for (Object think : List.of(true, false, "low", "medium", "high")) {
            Map<String, Object> arguments =
                    Map.of(
                            "connection",
                            "server",
                            "model",
                            "llm",
                            "think",
                            think,
                            "extract_reasoning",
                            "false",
                            "tools",
                            List.of("search"));
            OllamaSetupConfiguration configuration =
                    OllamaSetupConfiguration.fromArguments(arguments);
            assertThat(configuration.get(OllamaSetupConfiguration.TOOLS)).containsExactly("search");
            OllamaChatModelSetup setup =
                    new OllamaChatModelSetup(
                            new ResourceDescriptor(OllamaChatModelSetup.class.getName(), arguments),
                            NOOP);
            assertThat(setup.getToolNames()).containsExactly("search");
            assertThat(setup.getParameters())
                    .containsEntry("think", think)
                    .containsEntry("extract_reasoning", false);
            OllamaChatModelConnection connection =
                    new OllamaChatModelConnection(
                            new ResourceDescriptor(
                                    OllamaChatModelConnection.class.getName(),
                                    Map.of("host", "http://localhost:11434")),
                            NOOP);
            assertThat(
                            connection
                                    .buildRequest(List.of(), List.of(), setup.getParameters(), null)
                                    .getThink()
                                    .getValue())
                    .isEqualTo(think);
        }
    }

    @Test
    void rejectsInvalidProviderOptionsBeforeOpening() {
        for (String key : List.of("unknown", "additional_kwargs")) {
            Map<String, Object> arguments =
                    new HashMap<>(Map.of("connection", "server", "model", "llm"));
            arguments.put(key, null);
            assertThatThrownBy(
                            () ->
                                    new OllamaChatModelSetup(
                                            new ResourceDescriptor("test", arguments), NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @Test
    void modelOptionsAndOverridesReachSdk() {
        Map<String, Object> overrides =
                Map.of(
                        "model", "other",
                        "temperature", "1.5",
                        "num_ctx", "4096",
                        "think", "high",
                        "extract_reasoning", "false",
                        "seed", 7);
        Map<String, Object> arguments =
                Map.of(
                        "connection",
                        "server",
                        "model",
                        "llm",
                        "temperature",
                        -1,
                        "num_ctx",
                        2048,
                        "additional_kwargs",
                        overrides);
        OllamaSetupConfiguration configuration = OllamaSetupConfiguration.fromArguments(arguments);
        assertThat(configuration.get(OllamaSetupConfiguration.ADDITIONAL_KWARGS))
                .containsExactlyEntriesOf(Map.of("seed", 7));
        OllamaChatModelSetup setup =
                new OllamaChatModelSetup(new ResourceDescriptor("test", arguments), NOOP);
        Map<String, Object> parameters = setup.getParameters();
        var request =
                new OllamaChatModelConnection("http://localhost:11434", NOOP)
                        .buildRequest(List.of(), List.of(), parameters, null);
        assertThat(setup.getModel()).isEqualTo("other");
        assertThat(request.getModel()).isEqualTo(setup.getModel());
        assertThat(request.getThink().getValue()).isEqualTo("high");
        assertThat(request.getOptions())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("temperature", 1.5, "num_ctx", 4096, "seed", 7));
        assertThat(parameters).containsEntry("extract_reasoning", false);
    }

    @Test
    void keepAliveReachesSdkAsDuration() {
        Map<Object, String> durations =
                Map.of("10m", "10m", 0, "0s", -1, "-1s", 2.5, "2.5s", 0.000000001, "0.000000001s");
        var connection = new OllamaChatModelConnection("http://localhost:11434", NOOP);
        durations.forEach(
                (value, expected) -> {
                    Map<String, Object> arguments =
                            Map.of("connection", "server", "model", "llm", "keep_alive", value);
                    var setup =
                            new OllamaChatModelSetup(
                                    new ResourceDescriptor("test", arguments), NOOP);
                    var request =
                            connection.buildRequest(
                                    List.of(), List.of(), setup.getParameters(), null);
                    assertThat(request.getKeepAlive()).isEqualTo(expected);
                });
    }

    @Test
    void unsetOptionsAndNullOverridesAreOmitted() {
        for (boolean explicitNull : List.of(false, true)) {
            Map<String, Object> arguments =
                    new HashMap<>(Map.of("connection", "server", "model", "llm"));
            Map<String, Object> overrides = new HashMap<>();
            for (String key : List.of("temperature", "num_ctx", "think", "keep_alive")) {
                if (explicitNull) {
                    arguments.put(key, null);
                }
                overrides.put(key, null);
            }
            for (boolean override : List.of(false, true)) {
                if (override) {
                    arguments.put("think", true);
                    arguments.put("temperature", 0.5);
                    arguments.put("additional_kwargs", overrides);
                }
                var setup =
                        new OllamaChatModelSetup(new ResourceDescriptor("test", arguments), NOOP);
                assertThat(setup.getParameters())
                        .containsExactlyInAnyOrderEntriesOf(
                                Map.of("model", "llm", "extract_reasoning", true));
                var request =
                        new OllamaChatModelConnection("http://localhost:11434", NOOP)
                                .buildRequest(List.of(), List.of(), setup.getParameters(), null);
                assertThat(request.getThink()).isNull();
                assertThat(request.getKeepAlive()).isNull();
                assertThat(request.getOptions()).isNullOrEmpty();
                var json = Utils.getObjectMapper().valueToTree(request);
                assertThat(json.has("think")).isFalse();
                assertThat(json.has("keep_alive")).isFalse();
            }
        }
    }

    @Test
    void validatesDirectValuesAndMergedOverrides() {
        Map<String, List<Object>> invalid =
                Map.of(
                        "temperature", List.of(-1, Double.NaN, Double.POSITIVE_INFINITY),
                        "num_ctx", List.of(0, 1.5, true),
                        "think", List.of("invalid", 1, "true", "LOW"),
                        "extract_reasoning", Collections.singletonList(null),
                        "keep_alive", List.of(true, List.of(), Double.POSITIVE_INFINITY),
                        "model", Arrays.asList(null, "", " \t"));
        invalid.forEach(
                (key, values) ->
                        values.forEach(
                                value -> {
                                    for (boolean override : List.of(false, true)) {
                                        Map<String, Object> arguments =
                                                new HashMap<>(
                                                        Map.of(
                                                                "connection",
                                                                "server",
                                                                "model",
                                                                "llm"));
                                        if (override) {
                                            arguments.put(
                                                    "additional_kwargs",
                                                    Collections.singletonMap(key, value));
                                        } else {
                                            arguments.put(key, value);
                                        }
                                        assertThatThrownBy(
                                                        () ->
                                                                new OllamaChatModelSetup(
                                                                        new ResourceDescriptor(
                                                                                "test", arguments),
                                                                        NOOP))
                                                .isInstanceOf(IllegalArgumentException.class)
                                                .hasMessageContaining(key);
                                    }
                                }));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void zeroTemperatureIsPreserved(boolean override) {
        Map<String, Object> arguments =
                new HashMap<>(Map.of("connection", "server", "model", "llm"));
        arguments.put(
                override ? "additional_kwargs" : "temperature",
                override ? Map.of("temperature", 0) : 0);
        var setup = new OllamaChatModelSetup(new ResourceDescriptor("test", arguments), NOOP);
        var request =
                new OllamaChatModelConnection("http://localhost:11434", NOOP)
                        .buildRequest(List.of(), List.of(), setup.getParameters(), null);
        assertThat(request.getOptions()).containsEntry("temperature", 0.0);
    }

    @Test
    void additionalKwargsRejectsNonStringKeys() {
        Map<String, Object> arguments =
                Map.of(
                        "connection",
                        "server",
                        "model",
                        "llm",
                        "additional_kwargs",
                        Map.of(1, "invalid"));
        assertThatThrownBy(
                        () ->
                                new OllamaChatModelSetup(
                                        new ResourceDescriptor("test", arguments), NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("additional_kwargs");
    }

    @Test
    void modelUsesStringOptionParsingAtSetupAndPerCall() throws Exception {
        for (Object model : List.of("  llm  ", 42)) {
            String expected = model.toString();
            var descriptor =
                    new ResourceDescriptor("test", Map.of("connection", "server", "model", model));
            assertThat(new OllamaChatModelSetup(descriptor, NOOP).getModel()).isEqualTo(expected);

            var connection = mock(OllamaChatModelConnection.class);
            var setup = openedSetup(connection, Map.of("model", model));
            assertThat(setup.getModel()).isEqualTo(expected);
            var messages = List.of(ChatMessage.user("hi"));
            var other = openedSetup(connection, Map.of());
            other.chat(messages, List.of(), Map.of("model", model), null);
            Map<String, Object> params = other.getParameters();
            params.put("model", expected);
            verify(connection).chat(messages, List.of(), params);
            assertThat(other.getModel()).isEqualTo("llm");
        }
    }

    @Test
    void overridesCanSupplyOrReplaceTheModel() {
        for (Object original : new Object[] {null, " ", 42}) {
            Map<String, Object> arguments = new HashMap<>();
            arguments.put("connection", "server");
            if (original != null) {
                arguments.put("model", original);
            }
            arguments.put("additional_kwargs", Map.of("model", "effective"));
            OllamaChatModelSetup setup =
                    new OllamaChatModelSetup(new ResourceDescriptor("test", arguments), NOOP);
            assertThat(setup.getModel()).isEqualTo("effective");
            assertThat(setup.getParameters()).containsEntry("model", "effective");
        }
    }

    @Test
    void missingModelIsRejectedAtConstruction() {
        assertThat(OllamaSetupConfiguration.MODEL.isRequired()).isTrue();
        for (boolean explicitNull : new boolean[] {false, true}) {
            ResourceDescriptor.Builder builder =
                    ResourceDescriptor.Builder.newBuilder(OllamaChatModelSetup.class.getName())
                            .addInitialArgument("connection", "connection");
            if (explicitNull) {
                builder.addInitialArgument("model", null);
            }
            ResourceDescriptor descriptor = builder.build();
            assertThatThrownBy(() -> new OllamaChatModelSetup(descriptor, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("model");
        }
    }
}
