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
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    @DisplayName("Setup rejects a blank model instead of pulling and sending it")
    void testSetupBlankModelRejected(String model) {
        ResourceDescriptor desc = descriptorBuilder().addInitialArgument("model", model).build();

        assertThatThrownBy(() -> new OllamaEmbeddingModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Embedding model setup model must not be blank.");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("An omitted or null model is resolved by the setup")
    void testSetupDefaultModel(boolean explicitNull) {
        ResourceDescriptor.Builder builder = descriptorBuilder();
        if (explicitNull) {
            builder.addInitialArgument("model", null);
        }
        OllamaEmbeddingModelSetup setup = new OllamaEmbeddingModelSetup(builder.build(), NOOP);
        assertThat(setup.getModel()).isEqualTo("nomic-embed-text");
        assertThat(setup.getParameters()).containsEntry("model", setup.getModel());
    }
}
