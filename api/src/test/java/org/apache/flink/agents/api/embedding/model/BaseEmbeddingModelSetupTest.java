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

import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tests for how {@link BaseEmbeddingModelSetup} reads the {@code model} argument. */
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

    private static class TestSetup extends BaseEmbeddingModelSetup {
        TestSetup(Map<String, Object> arguments) {
            super(new ResourceDescriptor(TestSetup.class.getName(), arguments), null);
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }
    }
}
