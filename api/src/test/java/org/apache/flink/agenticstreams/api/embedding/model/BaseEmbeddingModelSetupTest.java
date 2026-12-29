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

package org.apache.flink.agenticstreams.api.embedding.model;

import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Tests for how {@link BaseEmbeddingModelSetup} parses its common arguments. */
class BaseEmbeddingModelSetupTest {

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("A blank model is rejected when the setup is created")
    void testBlankModelRejected(String model) {
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new TestSetup(Map.of("connection", "conn", "model", model)));

        assertEquals("Embedding model setup model must not be blank.", error.getMessage());
    }

    @Test
    @DisplayName("An omitted model is left unset rather than rejected")
    void testOmittedModelLeftUnset() {
        assertNull(new TestSetup(Map.of("connection", "conn")).getModel());
    }

    @Test
    @DisplayName("A descriptor without arguments reports the missing connection")
    void testNullArgumentsReportMissingConnection() {
        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> new TestSetup(null));

        assertEquals("connection: required option is missing", error.getMessage());
    }

    @Test
    @DisplayName("A descriptor setup keeps provider arguments for the provider constructor")
    void testDescriptorSetupIgnoresProviderArguments() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        TestSetup setup =
                new TestSetup(Map.of("connection", "conn", "provider_option", 1), context);

        setup.open();

        verify(context).getResource("conn", ResourceType.EMBEDDING_MODEL_CONNECTION);
    }

    @ParameterizedTest
    @MethodSource("invalidConnections")
    @DisplayName("A missing, blank, or non-string connection is rejected with its name")
    void testInvalidConnectionRejected(Object connection) {
        Map<String, Object> arguments = new HashMap<>();
        if (connection != null) {
            arguments.put("connection", connection);
        }

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> new TestSetup(arguments));

        assertTrue(error.getMessage().contains("connection"), error.getMessage());
    }

    static Stream<Object> invalidConnections() {
        return Stream.of(null, " ", 1);
    }

    @Test
    @DisplayName("The legacy descriptor constructor still requires a string model")
    void testDescriptorRejectsNonStringModel() {
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new TestSetup(Map.of("connection", "conn", "model", 1)));

        assertEquals("model: expected a string", error.getMessage());
    }

    @Test
    @DisplayName("The shared configuration rejects keys it does not declare")
    void testSharedConfigurationRejectsUnknownKeys() {
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                BaseEmbeddingModelSetupConfiguration.fromArguments(
                                        Map.of("connection", "conn", "dimensions", 256)));

        assertEquals("Unknown resource parameter: dimensions", error.getMessage());
    }

    @Test
    @DisplayName("Model is left to provider configurations rather than declared in common")
    void testSharedConfigurationDoesNotDeclareModel() {
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                BaseEmbeddingModelSetupConfiguration.fromArguments(
                                        Map.of("connection", "conn", "model", "m")));

        assertEquals("Unknown resource parameter: model", error.getMessage());
    }

    @ParameterizedTest
    @MethodSource("unsupportedExtras")
    void configurationsWithoutRequestOptionsRejectExplicitExtras(Object extras) {
        Map<String, Object> arguments =
                new HashMap<>(Map.of("connection", "conn", "model", "original"));
        arguments.put("additional_kwargs", extras);

        assertThatThrownBy(() -> new ProviderConfiguration(arguments, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("additional_kwargs");
    }

    static Stream<Object> unsupportedExtras() {
        return Stream.of(Map.of("model", "replacement"), Map.of());
    }

    @Test
    void configurationWithoutRequestOptionsRejectsReservedOverrides() {
        var config =
                BaseEmbeddingModelSetupConfiguration.fromArguments(Map.of("connection", "conn"));
        assertThatThrownBy(() -> config.parseParameters(Map.of("input", "other")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("input");
    }

    @ParameterizedTest
    @MethodSource("invalidRequestOptions")
    void rejectsInvalidRequestOptionsAtInitialization(ResourceOption<?> invalid) {
        Map<String, Object> arguments = Map.of("connection", "conn", "model", "m");
        List<ResourceOption<?>> options = List.of(ProviderConfiguration.MODEL, invalid);

        assertThatThrownBy(() -> new ProviderConfiguration(arguments, options))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(invalid.getKey());
    }

    static Stream<ResourceOption<?>> invalidRequestOptions() {
        return Stream.of(
                ProviderConfiguration.CONNECTION,
                ProviderConfiguration.ADDITIONAL_KWARGS,
                ResourceOption.builder("dimensons", Integer.class).build(),
                ResourceOption.builder("dimensions", Integer.class).build());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsNumericModelAtSetup(boolean fromExtras) {
        Map<String, Object> arguments =
                fromExtras
                        ? Map.of(
                                "connection",
                                "conn",
                                "model",
                                " ",
                                "additional_kwargs",
                                Map.of("model", 123))
                        : Map.of("connection", "conn", "model", 123);
        assertThatThrownBy(() -> new ProviderConfiguration(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model: expected a string");
    }

    @Test
    void overridesUseDeclaredOptionsForOneCallOnly() throws Exception {
        Map<String, Object> extras =
                Map.of(
                        "model",
                        "m",
                        "dimensions",
                        "512",
                        "options",
                        Map.of("a", 1, "b", 2),
                        "user",
                        "u");
        BaseEmbeddingModelConnection connection = mock(BaseEmbeddingModelConnection.class);
        BaseEmbeddingModelSetup setup =
                openSetup(
                        Map.of("connection", "conn", "dimensions", -1, "additional_kwargs", extras),
                        connection);
        Map<String, Object> defaults =
                Map.of(
                        "model",
                        "m",
                        "dimensions",
                        512,
                        "options",
                        Map.of("a", 1, "b", 2),
                        "user",
                        "u");
        assertThat(setup.getParameters()).isEqualTo(defaults);
        setup.getParameters().clear();
        List<TextBlock> blocks = List.of(new TextBlock("query"));
        setup.embed(blocks, Map.of("dimensions", 256L, "options", Map.of("a", 3)));
        verify(connection)
                .embed(
                        blocks,
                        Map.of(
                                "model",
                                "m",
                                "dimensions",
                                256,
                                "options",
                                Map.of("a", 3),
                                "user",
                                "u"));

        setup.embed(blocks, Collections.singletonMap("dimensions", null));
        Map<String, Object> cleared = new HashMap<>(defaults);
        cleared.put("dimensions", null);
        verify(connection).embed(blocks, cleared);
        setup.embed(blocks);
        verify(connection).embed(blocks, defaults);
        assertThat(setup.getModel()).isEqualTo("m");
    }

    @Test
    void rejectsInvalidWinnersAndReservedFieldsBeforeDispatch() throws Exception {
        BaseEmbeddingModelConnection connection = mock(BaseEmbeddingModelConnection.class);
        Map<String, Object> args =
                new HashMap<>(Map.of("connection", "conn", "model", "m", "dimensions", 512));
        BaseEmbeddingModelSetup setup = openSetup(args, connection);
        for (Map<String, Object> invalid :
                List.<Map<String, Object>>of(
                        Map.of("dimensions", 0),
                        Map.of("dimensions", 4294967808L),
                        Map.of("model", 456L),
                        Map.of("model", " "),
                        Map.of("input", "override"),
                        Map.of("self", "override"),
                        Map.of("connection", "other"),
                        Map.of("additional_kwargs", Map.of()),
                        Map.of("additional_kwargs", Map.of("dimensions", 256)),
                        Collections.singletonMap("additional_kwargs", null))) {
            String key = invalid.keySet().iterator().next();
            args.put("additional_kwargs", invalid);
            assertThatThrownBy(() -> new ProviderConfiguration(args))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
            assertThatThrownBy(() -> setup.embed(List.of(), invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
        verifyNoInteractions(connection);
    }

    private static BaseEmbeddingModelSetup openSetup(
            Map<String, Object> arguments, BaseEmbeddingModelConnection connection)
            throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        when(context.getResource("conn", ResourceType.EMBEDDING_MODEL_CONNECTION))
                .thenReturn(connection);
        ProviderSetup setup = new ProviderSetup(new ProviderConfiguration(arguments), context);
        setup.open();
        return setup;
    }

    private static class ProviderSetup extends BaseEmbeddingModelSetup {
        ProviderSetup(ProviderConfiguration config, ResourceContext context) {
            super(config, context);
            model = config.get(ProviderConfiguration.MODEL);
        }
    }

    private static class ProviderConfiguration extends BaseEmbeddingModelSetupConfiguration {
        public static final ResourceOption<String> MODEL =
                ResourceOption.builder("model", String.class)
                        .required()
                        .constraint(new NonBlank())
                        .build();
        public static final ResourceOption<Integer> DIMENSIONS =
                ResourceOption.builder("dimensions", Integer.class)
                        .constraint(NumericRange.atLeast(1))
                        .build();

        ProviderConfiguration(Map<String, Object> arguments) {
            this(arguments, List.of(MODEL, DIMENSIONS));
        }

        ProviderConfiguration(Map<String, Object> arguments, List<ResourceOption<?>> options) {
            super(arguments, options);
        }
    }

    private static class TestSetup extends BaseEmbeddingModelSetup {
        TestSetup(Map<String, Object> arguments) {
            this(arguments, null);
        }

        TestSetup(Map<String, Object> arguments, ResourceContext context) {
            super(new ResourceDescriptor(TestSetup.class.getName(), arguments), context);
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }
    }
}
