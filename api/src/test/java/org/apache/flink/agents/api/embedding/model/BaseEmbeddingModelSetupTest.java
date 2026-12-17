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

package org.apache.flink.agents.api.embedding.model;

import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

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
    @DisplayName("A non-string model is rejected rather than converted")
    void testNonStringModelRejected() {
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
