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

package org.apache.flink.agents.integrations.embeddingmodels.ollama;

import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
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
import static org.mockito.Mockito.verifyNoInteractions;

/** Tests for {@link OllamaEmbeddingModelSetup}. */
class OllamaEmbeddingModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static ResourceDescriptor.Builder descriptorBuilder() {
        return ResourceDescriptor.Builder.newBuilder(OllamaEmbeddingModelSetup.class.getName())
                .addInitialArgument("connection", "conn");
    }

    @Test
    @DisplayName("Setup getParameters includes the model")
    void testSetupParameters() {
        ResourceDescriptor desc =
                descriptorBuilder().addInitialArgument("model", "nomic-embed-text").build();

        assertThat(new OllamaEmbeddingModelSetup(desc, NOOP).getParameters())
                .containsEntry("model", "nomic-embed-text");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Setup rejects a blank model instead of sending it")
    void testSetupBlankModelRejected(String model) {
        ResourceDescriptor desc = descriptorBuilder().addInitialArgument("model", model).build();

        assertThatThrownBy(() -> new OllamaEmbeddingModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Embedding model setup model must not be blank.");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "omitted",
                "null",
                "null in additional_kwargs",
                "null in additional_kwargs over a set model"
            })
    @DisplayName("An omitted or null model uses the declared default")
    void testSetupDefaultModel(String form) {
        ResourceDescriptor.Builder builder = descriptorBuilder();
        if (form.equals("null")) {
            builder.addInitialArgument("model", null);
        } else if (form.startsWith("null in additional_kwargs")) {
            if (form.endsWith("over a set model")) {
                builder.addInitialArgument("model", "x");
            }
            Map<String, Object> extras = new HashMap<>();
            extras.put("model", null);
            builder.addInitialArgument("additional_kwargs", extras);
        }
        OllamaEmbeddingModelSetup setup = new OllamaEmbeddingModelSetup(builder.build(), NOOP);
        assertThat(setup.getModel()).isEqualTo("nomic-embed-text");
        assertThat(setup.getParameters()).containsEntry("model", setup.getModel());
    }

    @Test
    @DisplayName("getParameters carries truncate=true and omits an unset keep_alive")
    void testSetupDefaultParameters() {
        OllamaEmbeddingModelSetup setup =
                new OllamaEmbeddingModelSetup(descriptorBuilder().build(), NOOP);
        assertThat(setup.getParameters())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("model", "nomic-embed-text", "truncate", true));
    }

    @Test
    @DisplayName("typed values and flattened additional_kwargs reach getParameters")
    void testSetupConfiguredParameters() {
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("truncate", "false")
                        .addInitialArgument("keep_alive", "-1m")
                        .addInitialArgument("additional_kwargs", Map.of("num_ctx", 2048))
                        .build();
        assertThat(new OllamaEmbeddingModelSetup(desc, NOOP).getParameters())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "model",
                                "nomic-embed-text",
                                "truncate",
                                false,
                                "keep_alive",
                                "-1m",
                                "num_ctx",
                                2048));
    }

    @Test
    @DisplayName("additional_kwargs entries override the named parameters")
    void testAdditionalKwargsOverrideNamedParameters() {
        Map<String, Object> extras = new HashMap<>();
        extras.put("model", "extra");
        extras.put("truncate", false);
        extras.put("keep_alive", null);
        extras.put("num_ctx", 1);
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("model", "named")
                        .addInitialArgument("keep_alive", "5m")
                        .addInitialArgument("additional_kwargs", extras)
                        .build();
        OllamaEmbeddingModelSetup setup = new OllamaEmbeddingModelSetup(desc, NOOP);
        assertThat(setup.getModel()).isEqualTo("extra");
        assertThat(setup.getParameters())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("model", "extra", "truncate", false, "num_ctx", 1));
    }

    static Stream<Arguments> invalidOverrides() {
        return Stream.of(
                Arguments.of(Map.of("model", 5), "model: expected a string"),
                Arguments.of(
                        Map.of("model", " "), "Embedding model setup model must not be blank."),
                Arguments.of(Map.of("truncate", "yes"), "truncate"),
                Arguments.of(Collections.singletonMap("truncate", null), "truncate"),
                Arguments.of(
                        Map.of("keep_alive", true),
                        "keep_alive: expected a duration string or number of seconds"),
                Arguments.of(Map.of("keep_alive", Double.POSITIVE_INFINITY), "keep_alive"),
                Arguments.of(Map.of("input", "replacement"), "input"),
                Arguments.of(
                        Collections.singletonMap("additional_kwargs", null), "additional_kwargs"),
                Arguments.of(Map.of("additional_kwargs", Map.of()), "additional_kwargs"),
                Arguments.of(
                        Map.of("additional_kwargs", Map.of("num_ctx", 2048)), "additional_kwargs"));
    }

    @ParameterizedTest
    @MethodSource("invalidOverrides")
    @DisplayName("invalid setup extras and flat overrides fail before dispatch")
    void testInvalidOverridesRejected(Map<String, Object> extras, String message) throws Exception {
        ResourceDescriptor desc =
                descriptorBuilder().addInitialArgument("additional_kwargs", extras).build();
        assertThatThrownBy(() -> new OllamaEmbeddingModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);

        OllamaEmbeddingModelConnection connection = mock(OllamaEmbeddingModelConnection.class);
        OllamaEmbeddingModelSetup setup =
                new OllamaEmbeddingModelSetup(
                        descriptorBuilder().build(),
                        TestResourceContexts.fromGetResource((a, b) -> connection));
        setup.open();
        assertThatThrownBy(() -> setup.embed(List.of(), extras))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);
        verifyNoInteractions(connection);
    }

    static Stream<Arguments> invalidSetupArguments() {
        Map<Object, Object> nonStringKey = new HashMap<>();
        nonStringKey.put(1, 2);
        return Stream.of(
                Arguments.of("connection", 5, "connection: expected a string"),
                Arguments.of(
                        "connection", " ", "Embedding model setup connection must not be blank."),
                Arguments.of("model", 5, "model: expected a string"),
                Arguments.of("truncate", "yes", "truncate"),
                Arguments.of("truncate", 1, "truncate"),
                Arguments.of("truncate", null, "truncate"),
                Arguments.of(
                        "keep_alive",
                        true,
                        "keep_alive: expected a duration string or number of seconds"),
                Arguments.of(
                        "keep_alive",
                        Double.NaN,
                        "keep_alive: expected a duration string or number of seconds"),
                Arguments.of("additional_kwargs", List.of(1), "additional_kwargs: expected"),
                Arguments.of("additional_kwargs", null, "additional_kwargs: expected a map"),
                Arguments.of(
                        "additional_kwargs",
                        nonStringKey,
                        "additional_kwargs: expected string keys"),
                Arguments.of("think", true, "Unknown resource parameter: think"),
                Arguments.of("base_url", "http://x", "Unknown resource parameter: base_url"));
    }

    @ParameterizedTest
    @MethodSource("invalidSetupArguments")
    @DisplayName("invalid or unknown setup parameters fail naming the key")
    void testSetupRejectsInvalidParams(String key, Object value, String message) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("connection", "conn");
        arguments.put(key, value);
        ResourceDescriptor desc =
                new ResourceDescriptor(OllamaEmbeddingModelSetup.class.getName(), arguments);

        assertThatThrownBy(() -> new OllamaEmbeddingModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message)
                .hasMessageContaining(key);
    }

    @Test
    @DisplayName("a setup without connection fails")
    void testSetupRequiresConnection() {
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelSetup(
                                        new ResourceDescriptor(
                                                OllamaEmbeddingModelSetup.class.getName(),
                                                Map.of()),
                                        NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("connection:");
    }
}
