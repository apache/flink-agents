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

package org.apache.flink.agents.integrations.chatmodels.openai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link AzureOpenAIChatModelSetup}. */
class AzureOpenAIChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    /** Rejects a member that appears twice, so a token limit sent twice fails the test. */
    private static final ObjectMapper STRICT_JSON =
            new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private static ResourceDescriptor.Builder descriptorBuilder() {
        return ResourceDescriptor.Builder.newBuilder(AzureOpenAIChatModelSetup.class.getName())
                .addInitialArgument("connection", "test");
    }

    private static ResourceDescriptor.Builder chatDescriptor() {
        return descriptorBuilder().addInitialArgument("model", "my-deployment");
    }

    /**
     * Sends the setup's parameters through a connection in one chat call and returns the body the
     * endpoint received.
     */
    private static JsonNode requestBody(ResourceDescriptor setupDescriptor) throws Exception {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReason("stop")) {
            // A loopback endpoint is a custom gateway rather than an *.openai.azure.com resource,
            // so LEGACY is what builds the deployment-scoped Azure request path against it.
            AzureOpenAIChatModelConnection connection =
                    new AzureOpenAIChatModelConnection(
                            ResourceDescriptor.Builder.newBuilder(
                                            AzureOpenAIChatModelConnection.class.getName())
                                    .addInitialArgument("api_key", "test-key")
                                    .addInitialArgument("api_version", "2024-10-21")
                                    .addInitialArgument("azure_endpoint", endpoint.baseUrl())
                                    .addInitialArgument("azure_url_path_mode", "LEGACY")
                                    .build(),
                            NOOP);
            try {
                AzureOpenAIChatModelSetup setup =
                        new AzureOpenAIChatModelSetup(setupDescriptor, NOOP);
                connection.chat(
                        List.of(new ChatMessage(MessageRole.USER, "hi")),
                        List.of(),
                        setup.getParameters(),
                        null);
                return STRICT_JSON.readTree(endpoint.lastRequestBody());
            } finally {
                connection.close();
            }
        }
    }

    @Test
    @DisplayName("getParameters includes model and default logprobs=false")
    void testGetParametersMinimal() {
        ResourceDescriptor desc =
                descriptorBuilder().addInitialArgument("model", "my-deployment").build();
        AzureOpenAIChatModelSetup setup = new AzureOpenAIChatModelSetup(desc, NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params).containsEntry("model", "my-deployment");
        assertThat(params).containsEntry("logprobs", false);
        assertThat(params)
                .doesNotContainKeys(
                        "temperature",
                        "max_completion_tokens",
                        "max_tokens",
                        "model_of_azure_deployment");
    }

    @Test
    @DisplayName("getParameters includes all explicitly-set fields")
    void testGetParametersAllFields() {
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("model", "my-deployment")
                        .addInitialArgument("model_of_azure_deployment", "gpt-4o")
                        .addInitialArgument("temperature", 0.3d)
                        .addInitialArgument("max_completion_tokens", 500)
                        .addInitialArgument("logprobs", true)
                        .build();
        AzureOpenAIChatModelSetup setup = new AzureOpenAIChatModelSetup(desc, NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params)
                .containsEntry("model", "my-deployment")
                .containsEntry("model_of_azure_deployment", "gpt-4o")
                .containsEntry("temperature", 0.3d)
                .containsEntry("max_completion_tokens", 500)
                .containsEntry("logprobs", true);
    }

    @Test
    @DisplayName("getParameters nests additional_kwargs under a dedicated key")
    void testGetParametersNestsAdditionalKwargs() {
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("model", "my-deployment")
                        .addInitialArgument(
                                "additional_kwargs", Map.of("seed", 42, "user", "user-123"))
                        .build();
        AzureOpenAIChatModelSetup setup = new AzureOpenAIChatModelSetup(desc, NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params)
                .containsEntry("model", "my-deployment")
                .containsEntry("additional_kwargs", Map.of("seed", 42, "user", "user-123"))
                .doesNotContainKeys("seed", "user");
    }

    @Test
    @DisplayName("temperature must be in [0.0, 2.0]")
    void testTemperatureValidation() {
        ResourceDescriptor tooHigh =
                descriptorBuilder()
                        .addInitialArgument("model", "m")
                        .addInitialArgument("temperature", 2.5d)
                        .build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(tooHigh, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("temperature must be between 0.0 and 2.0");

        ResourceDescriptor negative =
                descriptorBuilder()
                        .addInitialArgument("model", "m")
                        .addInitialArgument("temperature", -0.1d)
                        .build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(negative, NOOP))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -5})
    @DisplayName("max_completion_tokens must be greater than 0")
    void testMaxCompletionTokensValidation(int limit) {
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("model", "m")
                        .addInitialArgument("max_completion_tokens", limit)
                        .build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_completion_tokens must be greater than 0");
    }

    @Test
    @DisplayName("The old max_tokens argument is not read")
    void testOldMaxTokensArgumentNotRead() {
        ResourceDescriptor desc =
                descriptorBuilder()
                        .addInitialArgument("model", "my-deployment")
                        .addInitialArgument("max_tokens", 500)
                        .build();
        AzureOpenAIChatModelSetup setup = new AzureOpenAIChatModelSetup(desc, NOOP);

        assertThat(setup.getParameters()).doesNotContainKeys("max_tokens", "max_completion_tokens");
    }

    @Test
    @DisplayName("max_completion_tokens reaches the request body under the same name")
    void testMaxCompletionTokensReachesRequestBody() throws Exception {
        JsonNode body =
                requestBody(
                        chatDescriptor().addInitialArgument("max_completion_tokens", 256).build());

        assertThat(body.path("max_completion_tokens").asInt()).isEqualTo(256);
        assertThat(body.has("max_tokens")).isFalse();
    }

    @Test
    @DisplayName("An unset token limit sends neither field")
    void testUnsetTokenLimitSendsNeitherField() throws Exception {
        JsonNode body = requestBody(chatDescriptor().build());

        assertThat(body.has("max_completion_tokens")).isFalse();
        assertThat(body.has("max_tokens")).isFalse();
    }

    @Test
    @DisplayName("max_tokens in additional_kwargs is sent as is, for deployments that need it")
    void testMaxTokensInAdditionalKwargsPassesThrough() throws Exception {
        JsonNode body =
                requestBody(
                        chatDescriptor()
                                .addInitialArgument("additional_kwargs", Map.of("max_tokens", 256))
                                .build());

        assertThat(body.path("max_tokens").asInt()).isEqualTo(256);
        assertThat(body.has("max_completion_tokens")).isFalse();
    }

    @Test
    @DisplayName(
            "max_completion_tokens in additional_kwargs is rejected like the other typed fields")
    void testMaxCompletionTokensInAdditionalKwargsRejected() {
        ResourceDescriptor desc =
                chatDescriptor()
                        .addInitialArgument(
                                "additional_kwargs", Map.of("max_completion_tokens", 256))
                        .build();

        assertThatThrownBy(() -> requestBody(desc))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("additional_kwargs")
                .hasMessageContaining("max_completion_tokens");
    }

    @Test
    @DisplayName("Extends BaseChatModelSetup")
    void testInheritance() {
        ResourceDescriptor desc = descriptorBuilder().addInitialArgument("model", "m").build();
        assertThat(new AzureOpenAIChatModelSetup(desc, NOOP))
                .isInstanceOf(BaseChatModelSetup.class);
    }

    @Test
    @DisplayName("model field is preserved through descriptor round-trip")
    void testModelFieldRoundtrip() {
        ResourceDescriptor desc =
                descriptorBuilder().addInitialArgument("model", "test-deployment").build();
        AzureOpenAIChatModelSetup setup = new AzureOpenAIChatModelSetup(desc, NOOP);
        assertThat(setup.getParameters()).containsEntry("model", "test-deployment");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Constructor rejects a blank model")
    void testBlankModelRejected(String model) {
        ResourceDescriptor desc = descriptorBuilder().addInitialArgument("model", model).build();

        assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Chat model setup model must not be blank.");
    }

    @Test
    void missingModelIsRejectedAtConstruction() {
        for (boolean explicitNull : new boolean[] {false, true}) {
            ResourceDescriptor.Builder builder =
                    ResourceDescriptor.Builder.newBuilder(AzureOpenAIChatModelSetup.class.getName())
                            .addInitialArgument("connection", "connection");
            if (explicitNull) {
                builder.addInitialArgument("model", null);
            }
            ResourceDescriptor descriptor = builder.build();
            assertThatThrownBy(() -> new AzureOpenAIChatModelSetup(descriptor, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("model");
        }
    }
}
