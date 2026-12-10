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

package org.apache.flink.agents.integrations.chatmodels.bedrock;

import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link BedrockChatModelSetup}. */
class BedrockChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    @Test
    @DisplayName("getParameters includes model and default temperature")
    void testGetParametersDefaults() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockChatModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", "us.anthropic.claude-sonnet-4-20250514-v1:0")
                        .build();
        BedrockChatModelSetup setup = new BedrockChatModelSetup(desc, NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params).containsEntry("model", "us.anthropic.claude-sonnet-4-20250514-v1:0");
        assertThat(params).containsEntry("temperature", 0.1);
    }

    @Test
    @DisplayName("getParameters uses custom temperature")
    void testGetParametersCustomTemperature() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockChatModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", "test-model")
                        .addInitialArgument("temperature", 0.7)
                        .build();
        BedrockChatModelSetup setup = new BedrockChatModelSetup(desc, NOOP);

        assertThat(setup.getParameters()).containsEntry("temperature", 0.7);
    }

    @Test
    @DisplayName("Extends BaseChatModelSetup")
    void testInheritance() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockChatModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", "m")
                        .build();
        assertThat(new BedrockChatModelSetup(desc, NOOP)).isInstanceOf(BaseChatModelSetup.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Constructor rejects a blank model instead of leaving it to the connection")
    void testBlankModelRejected(String model) {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockChatModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", model)
                        .build();

        assertThatThrownBy(() -> new BedrockChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Chat model setup model must not be blank.");
    }

    @Test
    void missingModelIsRejectedAtConstruction() {
        for (boolean explicitNull : new boolean[] {false, true}) {
            ResourceDescriptor.Builder builder =
                    ResourceDescriptor.Builder.newBuilder(BedrockChatModelSetup.class.getName())
                            .addInitialArgument("connection", "connection");
            if (explicitNull) {
                builder.addInitialArgument("model", null);
            }
            ResourceDescriptor descriptor = builder.build();
            assertThatThrownBy(() -> new BedrockChatModelSetup(descriptor, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("model");
        }
    }
}
