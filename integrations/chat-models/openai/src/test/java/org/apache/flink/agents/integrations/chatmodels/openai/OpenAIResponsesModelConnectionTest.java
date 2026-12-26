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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.core.ObjectMappers;
import com.openai.errors.BadRequestException;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseReasoningItem;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.ReasoningBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link OpenAIResponsesModelConnection} — constructor validation, default
 * resolution and error propagation, none of which need a live API call.
 */
class OpenAIResponsesModelConnectionTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static ResourceDescriptor.Builder connectionDescriptor() {
        return ResourceDescriptor.Builder.newBuilder(
                OpenAIResponsesModelConnection.class.getName());
    }

    private static OpenAIResponsesModelConnection connection() {
        ResourceDescriptor desc =
                connectionDescriptor().addInitialArgument("api_key", "test-key").build();
        return new OpenAIResponsesModelConnection(desc, NOOP);
    }

    private static OpenAIResponsesModelConnection connection(String apiBaseUrl) {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(
                                OpenAIResponsesModelConnection.class.getName())
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("api_base_url", apiBaseUrl)
                        .build();
        return new OpenAIResponsesModelConnection(desc, NOOP);
    }

    private static Map<String, Object> params(Object model) {
        Map<String, Object> params = new HashMap<>();
        params.put("model", model);
        return params;
    }

    private static List<ChatMessage> userMessage() {
        return List.of(new ChatMessage(MessageRole.USER, "hi"));
    }

    @Test
    void rejectsFractionalTokenLimit() throws IOException {
        try (FakeOpenAIErrorEndpoint endpoint = FakeOpenAIErrorEndpoint.rejectingWith400()) {
            OpenAIResponsesModelConnection connection = connection(endpoint.baseUrl());
            Map<String, Object> parameters = params("gpt-4o");
            parameters.put("max_output_tokens", 2.5);
            assertThatThrownBy(() -> connection.chat(userMessage(), List.of(), parameters))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max_output_tokens");
        }
    }

    @Test
    void testInvalidRequestModelIsRejected() throws IOException {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReason("stop")) {
            OpenAIResponsesModelConnection connection = connection(endpoint.baseUrl());
            for (Map<String, Object> parameters :
                    Arrays.asList(
                            null,
                            Map.<String, Object>of(),
                            params(null),
                            params(""),
                            params(" \t\n"),
                            params(42))) {
                Map<String, Object> original =
                        parameters == null ? null : new HashMap<>(parameters);
                assertThatThrownBy(() -> connection.chat(userMessage(), List.of(), parameters))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("'model' must be a non-blank string");
                assertThat(parameters).isEqualTo(original);
            }
            assertThat(endpoint.lastRequestBody()).isNull();
        }
    }

    @Test
    @DisplayName("Constructor throws when api_key is missing")
    void testConstructorMissingApiKey() {
        ResourceDescriptor desc = connectionDescriptor().build();
        assertThatThrownBy(() -> new OpenAIResponsesModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("api_key");
    }

    @Test
    @DisplayName("Constructor succeeds with api_key only (no network call)")
    void testConstructorMinimal() {
        ResourceDescriptor desc =
                connectionDescriptor().addInitialArgument("api_key", "test-key").build();
        OpenAIResponsesModelConnection conn = new OpenAIResponsesModelConnection(desc, NOOP);
        assertThat(conn).isInstanceOf(BaseChatModelConnection.class);
    }

    @Test
    @DisplayName("Defaults resolve to timeout=60 and max_retries=3 when not specified")
    void testDefaultTimeoutAndMaxRetries() {
        ResourceDescriptor desc =
                connectionDescriptor().addInitialArgument("api_key", "test-key").build();
        OpenAIResponsesModelConnection conn = new OpenAIResponsesModelConnection(desc, NOOP);

        assertThat(conn.getTimeout())
                .isEqualTo(Duration.ofSeconds(OpenAIChatCompletionsUtils.DEFAULT_TIMEOUT_SECONDS));
        assertThat(conn.getMaxRetries()).isEqualTo(OpenAIChatCompletionsUtils.DEFAULT_MAX_RETRIES);
    }

    @Test
    @DisplayName("Explicit timeout and max_retries override the defaults")
    void testExplicitOverrides() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("timeout", Duration.ofSeconds(120))
                        .addInitialArgument("max_retries", 5)
                        .build();
        OpenAIResponsesModelConnection conn = new OpenAIResponsesModelConnection(desc, NOOP);

        assertThat(conn.getTimeout()).isEqualTo(Duration.ofSeconds(120));
        assertThat(conn.getMaxRetries()).isEqualTo(5);
    }

    @Test
    @DisplayName("Negative timeout throws IllegalArgumentException")
    void testNegativeTimeoutThrows() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("timeout", Duration.ofSeconds(-5))
                        .build();
        assertThatThrownBy(() -> new OpenAIResponsesModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout");
    }

    @Test
    @DisplayName("Negative max_retries throws IllegalArgumentException")
    void testNegativeMaxRetriesThrows() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("max_retries", -1)
                        .build();
        assertThatThrownBy(() -> new OpenAIResponsesModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_retries");
    }

    @Test
    @DisplayName("Negative fractional timeout throws instead of truncating to zero")
    void testNegativeFractionalTimeoutThrows() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("timeout", Duration.ofMillis(-500))
                        .build();
        assertThatThrownBy(() -> new OpenAIResponsesModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout");
    }

    @Test
    @DisplayName("Fractional max_retries throws instead of truncating")
    void testFractionalMaxRetriesThrows() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("max_retries", 2.5)
                        .build();
        assertThatThrownBy(() -> new OpenAIResponsesModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_retries");
    }

    @Test
    @DisplayName("Negative fractional max_retries throws instead of truncating to zero")
    void testNegativeFractionalMaxRetriesThrows() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("max_retries", -0.5)
                        .build();
        assertThatThrownBy(() -> new OpenAIResponsesModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_retries");
    }

    @Test
    @DisplayName("max_retries beyond int range throws instead of overflowing")
    void testOverflowMaxRetriesThrows() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("max_retries", 4294967296L)
                        .build();
        assertThatThrownBy(() -> new OpenAIResponsesModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_retries");
    }

    @Test
    @DisplayName("Zero timeout disables the effective SDK timeout")
    void testZeroTimeoutDisablesSdkTimeout() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("timeout", Duration.ZERO)
                        .build();
        OpenAIResponsesModelConnection conn = new OpenAIResponsesModelConnection(desc, NOOP);
        assertThat(conn.getTimeout()).isEqualTo(Duration.ZERO);
        OpenAIClientTestUtils.assertNoTimeoutConfigured(conn);
    }

    @Test
    @DisplayName("Sub-millisecond timeout rounds up to the SDK precision")
    void testSubMillisecondTimeoutRoundsUpToSdkPrecision() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("timeout", Duration.ofNanos(100_000))
                        .build();
        OpenAIResponsesModelConnection conn = new OpenAIResponsesModelConnection(desc, NOOP);
        assertThat(conn.getTimeout()).isEqualTo(Duration.ofMillis(1));
    }

    @Test
    @DisplayName("Zero max_retries is accepted as valid")
    void testZeroMaxRetriesAccepted() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("max_retries", 0)
                        .build();
        OpenAIResponsesModelConnection conn = new OpenAIResponsesModelConnection(desc, NOOP);
        assertThat(conn.getMaxRetries()).isEqualTo(0);
    }

    @Test
    @DisplayName("A request-building failure reaches the caller as its own type, not a wrapper")
    void testRequestBuildingFailurePropagatesUnwrapped() {
        List<ChatMessage> unsupportedMessage =
                List.of(
                        ChatMessage.assistant(
                                List.of(
                                        ImageBlock.fromUrl(
                                                "image/png", "https://example.com/image.png"))));

        assertThatThrownBy(() -> connection().chat(unsupportedMessage, List.of(), params("gpt-4o")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("image");
    }

    @Test
    @DisplayName("A provider error reaches the caller as the SDK exception carrying its payload")
    void testProviderErrorPropagatesUnwrapped() throws IOException {
        try (FakeOpenAIErrorEndpoint endpoint = FakeOpenAIErrorEndpoint.rejectingWith400()) {
            OpenAIResponsesModelConnection connection = connection(endpoint.baseUrl());

            assertThatThrownBy(() -> connection.chat(userMessage(), List.of(), params("gpt-4o")))
                    .isInstanceOfSatisfying(
                            BadRequestException.class,
                            e -> {
                                assertThat(e.statusCode()).isEqualTo(400);
                                assertThat(e.code()).contains(FakeOpenAIErrorEndpoint.ERROR_CODE);
                            })
                    .hasMessageContaining(FakeOpenAIErrorEndpoint.ERROR_MESSAGE);
        }
    }

    @Test
    void testRefusalPreservesProviderText() throws IOException {
        Response response =
                ObjectMappers.jsonMapper()
                        .readValue(
                                "{\"output\":[{\"type\":\"message\",\"role\":\"assistant\","
                                        + "\"content\":[{\"type\":\"refusal\",\"refusal\":\"Cannot help\"}]}]}",
                                Response.class);

        ChatMessage message = OpenAIResponsesUtils.convertResponse(response);

        assertThat(message.getMetadata()).containsEntry("refusal", "Cannot help");
    }

    @Test
    void testReasoningAndToolCallRoundTripPreservesOrder() throws Exception {
        ObjectMapper mapper = ObjectMappers.jsonMapper();
        ResponseReasoningItem reasoning =
                mapper.readValue(
                        "{\"id\":\"rs_1\",\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"Think first\"}],\"encrypted_content\":\"opaque\"}",
                        ResponseReasoningItem.class);
        Response response = org.mockito.Mockito.mock(Response.class);
        org.mockito.Mockito.when(response.outputOrThrow())
                .thenReturn(
                        List.of(
                                ResponseOutputItem.ofReasoning(reasoning),
                                ResponseOutputItem.ofFunctionCall(
                                        ResponseFunctionToolCall.builder()
                                                .id("fc_1")
                                                .callId("call_1")
                                                .name("lookup")
                                                .arguments("{\"key\":\"value\"}")
                                                .build()),
                                ResponseOutputItem.ofFunctionCall(
                                        ResponseFunctionToolCall.builder()
                                                .callId("call_2")
                                                .name("noArguments")
                                                .arguments("")
                                                .build())));
        ChatMessage message = OpenAIResponsesUtils.convertResponse(response);
        // Flink 1.20 restores the maps by adding entries.
        ((ReasoningBlock) message.getBlocks().get(0)).getMetadata().put("added", 1);
        message.getToolCalls().get(1).getInput().put("added", 1);
        assertThat(message.getBlocks().get(0)).isInstanceOf(ReasoningBlock.class);
        assertThat(((ReasoningBlock) message.getBlocks().get(0)).getText())
                .isEqualTo("Think first");
        assertThat(message.getToolCalls().get(0).getCallId()).isEqualTo("call_1");
        // Replay after framework JSON serialization, not just the SDK objects in memory.
        message = ChatMessage.fromMap(message.toMap());
        List<ResponseInputItem> items = OpenAIResponsesUtils.convertSingleMessage(message);
        assertThat(items).hasSize(3);
        assertThat(mapper.valueToTree(items.get(0).asReasoning()).toString())
                .isEqualTo(mapper.valueToTree(reasoning).toString());
        assertThat(items.get(1).asFunctionCall().callId()).contains("call_1");
        assertThat(items.get(1).asFunctionCall().id()).hasValue("fc_1");
    }
}
