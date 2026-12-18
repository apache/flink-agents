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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.openai.core.ObjectMappers;
import com.openai.errors.BadRequestException;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Checks setup parameters in the actual HTTP request sent by the SDK. */
class OpenAISetupRequestParametersTest {
    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static BaseChatModelSetup setup(boolean responses, Map<String, Object> arguments) {
        return setup(responses, arguments, NOOP);
    }

    private static BaseChatModelSetup setup(
            boolean responses, Map<String, Object> arguments, ResourceContext context) {
        ResourceDescriptor.Builder builder =
                ResourceDescriptor.Builder.newBuilder(
                                responses
                                        ? OpenAIResponsesModelSetup.class.getName()
                                        : OpenAICompletionsSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", "gpt-6-luna");
        arguments.forEach(builder::addInitialArgument);
        return responses
                ? new OpenAIResponsesModelSetup(builder.build(), context)
                : new OpenAICompletionsSetup(builder.build(), context);
    }

    private static JsonNode request(boolean responses, Map<String, Object> arguments)
            throws Exception {
        return request(responses, arguments, Map.of());
    }

    private static JsonNode request(
            boolean responses, Map<String, Object> arguments, Map<String, Object> overrides)
            throws Exception {
        return request(responses, arguments, overrides, false);
    }

    private static JsonNode request(
            boolean responses,
            Map<String, Object> arguments,
            Map<String, Object> overrides,
            boolean withTools)
            throws Exception {
        try (FakeOpenAIErrorEndpoint endpoint = FakeOpenAIErrorEndpoint.rejectingWith400()) {
            ResourceDescriptor descriptor =
                    ResourceDescriptor.Builder.newBuilder(
                                    responses
                                            ? OpenAIResponsesModelConnection.class.getName()
                                            : OpenAICompletionsConnection.class.getName())
                            .addInitialArgument("api_key", "test-key")
                            .addInitialArgument("api_base_url", endpoint.baseUrl())
                            .build();
            BaseChatModelConnection connection =
                    responses
                            ? new OpenAIResponsesModelConnection(descriptor, NOOP)
                            : new OpenAICompletionsConnection(descriptor, NOOP);
            try {
                BaseChatModelSetup setup =
                        setup(
                                responses,
                                arguments,
                                TestResourceContexts.fromGetResource((name, type) -> connection));
                setup.open();
                setup.chat(
                        List.of(new ChatMessage(MessageRole.USER, "hi")),
                        withTools
                                ? List.of(new OpenAICompletionsSetupTest.StubTool("echo"))
                                : List.of(),
                        overrides,
                        null);
                throw new AssertionError("Expected the test endpoint to reject the request");
            } catch (BadRequestException expected) {
                return ObjectMappers.jsonMapper()
                        .reader()
                        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                        .readTree(endpoint.requestBody());
            } finally {
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void defaultsOmitTemperatureAndReasoning(boolean responses) throws Exception {
        JsonNode body = request(responses, Map.of());
        assertThat(body.has("temperature")).isFalse();
        assertThat(body.has("reasoning")).isFalse();
        assertThat(body.has("reasoning_effort")).isFalse();
        assertStore(body, false);
        assertThat(body.has("top_p")).isFalse();
        assertThat(body.has("parallel_tool_calls")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitNullOverridesReachTheSdk(boolean responses) throws Exception {
        Map<String, Object> overrides = new HashMap<>();
        overrides.put("temperature", null);
        overrides.put("top_p", null);
        overrides.put("parallel_tool_calls", null);
        if (responses) {
            overrides.put("max_output_tokens", null);
            overrides.put("reasoning", null);
            overrides.put("instructions", null);
        } else {
            overrides.put("max_completion_tokens", null);
            overrides.put("reasoning_effort", null);
        }

        // The default model normally gets reasoning_effort="none" when tools are present.
        JsonNode body = request(responses, Map.of("temperature", 0.7), overrides, true);
        for (String key : overrides.keySet()) {
            assertThat(body.path(key).isNull()).as(key).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsNullOverridesForModelAndDefaultedOptions(boolean responses) {
        for (String key : List.of("model", "strict", "store")) {
            assertThatThrownBy(
                            () -> request(responses, Map.of(), Collections.singletonMap(key, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitTemperatureReachesRequest(boolean responses) throws Exception {
        for (double temperature : new double[] {0.0, 0.3, 2.0}) {
            assertTemperature(request(responses, Map.of("temperature", temperature)), temperature);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void additionalTemperatureReachesRequestAndOverridesExplicitValue(boolean responses)
            throws Exception {
        assertTemperature(
                request(responses, Map.of("additional_kwargs", Map.of("temperature", 0.0))), 0.0);
        assertTemperature(
                request(
                        responses,
                        Map.of(
                                "temperature",
                                0.3,
                                "additional_kwargs",
                                Map.of("temperature", 0.7))),
                0.7);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidExplicitTemperatureIsRejected(boolean responses) {
        for (double temperature : new double[] {-0.1, 2.1}) {
            assertThatThrownBy(() -> setup(responses, Map.of("temperature", temperature)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("temperature");
        }
    }

    @Test
    void unsetOutputLimitIsOmitted() throws Exception {
        JsonNode body = request(true, Map.of());
        assertThat(body.has("max_output_tokens")).isFalse();
        assertThat(body.has("max_tokens")).isFalse();
    }

    @Test
    void explicitOutputLimitReachesRequestUnderMaxOutputTokens() throws Exception {
        for (int limit : new int[] {1, 2048}) {
            assertOutputLimit(request(true, Map.of("max_output_tokens", limit)), limit);
        }
    }

    @Test
    void additionalOutputLimitReachesRequestAndOverridesExplicitValue() throws Exception {
        assertOutputLimit(
                request(true, Map.of("additional_kwargs", Map.of("max_output_tokens", 128))), 128);
        assertOutputLimit(
                request(
                        true,
                        Map.of(
                                "max_output_tokens",
                                64,
                                "additional_kwargs",
                                Map.of("max_output_tokens", 256))),
                256);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void invalidExplicitOutputLimitIsRejected(int limit) {
        assertThatThrownBy(() -> setup(true, Map.of("max_output_tokens", limit)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_output_tokens");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsUnknownSetupParameters(boolean responses) {
        assertThatThrownBy(() -> setup(responses, Map.of("max_tokens", 2048)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_tokens");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void additionalKwargsAreOnlyAllowedAtSetupInitialization(boolean responses) throws Exception {
        Map<String, Object> extras =
                Map.of("temperature", "0.5", "metadata", Map.of("tag", "setup"));
        Map<String, Object> arguments = Map.of("temperature", 3, "additional_kwargs", extras);
        assertThat(setup(responses, arguments).getParameters())
                .containsEntry("temperature", 0.5)
                .containsEntry("metadata", Map.of("tag", "setup"))
                .doesNotContainKey("additional_kwargs");
        JsonNode body = request(responses, arguments, Map.of("temperature", 0.7));
        assertTemperature(body, 0.7);
        assertThat(body.path("metadata").path("tag").textValue()).isEqualTo("setup");
        assertThat(body.has("additional_kwargs")).isFalse();
        assertThatThrownBy(() -> setup(responses, Map.of("additional_kwargs", arguments)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("additional_kwargs");
        for (Object value : new Object[] {extras, Map.of(), null}) {
            assertThatThrownBy(
                            () ->
                                    request(
                                            responses,
                                            arguments,
                                            Collections.singletonMap("additional_kwargs", value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("additional_kwargs");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitStoreReachesRequest(boolean responses) throws Exception {
        for (boolean store : List.of(true, false)) {
            assertStore(request(responses, Map.of("store", store)), store);
            Map<String, Object> setup =
                    Map.of("store", !store, "additional_kwargs", Map.of("store", store));
            assertStore(request(responses, setup), store);
            assertStore(request(responses, setup, Map.of("store", !store)), !store);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void samplingAndToolOptionsReachTheRequest(boolean responses) throws Exception {
        Map<String, Object> setup =
                Map.of(
                        "top_p",
                        0.5,
                        "parallel_tool_calls",
                        true,
                        "additional_kwargs",
                        Map.of("top_p", "0", "parallel_tool_calls", "false"));
        JsonNode body = request(responses, setup, Map.of(), true);
        assertThat(body.path("top_p").isNumber()).isTrue();
        assertThat(body.path("top_p").doubleValue()).isZero();
        assertThat(body.path("parallel_tool_calls").isBoolean()).isTrue();
        assertThat(body.path("parallel_tool_calls").booleanValue()).isFalse();
        Map<String, Object> overrides = Map.of("top_p", 1, "parallel_tool_calls", true);
        JsonNode overridden = request(responses, setup, overrides, true);
        assertThat(overridden.path("top_p").doubleValue()).isEqualTo(1.0);
        assertThat(overridden.path("parallel_tool_calls").booleanValue()).isTrue();
        assertThat(request(responses, setup, overrides).has("parallel_tool_calls")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsInvalidSamplingAndToolOptions(boolean responses) {
        for (Object value : List.of(-0.1, 1.1, Double.NaN, true)) {
            assertThatThrownBy(() -> setup(responses, Map.of("top_p", value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("top_p");
            assertThatThrownBy(() -> request(responses, Map.of(), Map.of("top_p", value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("top_p");
        }
        for (String name : List.of("parallel_tool_calls", "store")) {
            assertThatThrownBy(
                            () ->
                                    setup(
                                            responses,
                                            Map.of("additional_kwargs", Map.of(name, "maybe"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(name);
            assertThatThrownBy(() -> request(responses, Map.of(), Map.of(name, "maybe")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(name);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void validatesNamedOptionsInSetupAndOverrides(boolean responses) {
        String limit = responses ? "max_output_tokens" : "max_completion_tokens";
        for (Object invalid : List.of(1.5, 4294967297L, -1, true)) {
            assertThatThrownBy(() -> setup(responses, Map.of(limit, invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(limit);
            assertThatThrownBy(
                            () ->
                                    setup(
                                            responses,
                                            Map.of("additional_kwargs", Map.of(limit, invalid))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(limit);
            assertThatThrownBy(() -> request(responses, Map.of(), Map.of(limit, invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(limit);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void validatesConnectionOptionsBeforeCreatingTheClient(boolean responses) {
        for (Map.Entry<String, Object> invalid :
                Map.<String, Object>of(
                                "model",
                                "wrong-owner",
                                "api_base_url",
                                " ",
                                "default_headers",
                                Map.of("X-Test", 2),
                                "max_retries",
                                1.5)
                        .entrySet()) {
            ResourceDescriptor descriptor =
                    ResourceDescriptor.Builder.newBuilder(
                                    responses
                                            ? OpenAIResponsesModelConnection.class.getName()
                                            : OpenAICompletionsConnection.class.getName())
                            .addInitialArgument("api_key", "test-key")
                            .addInitialArgument(invalid.getKey(), invalid.getValue())
                            .build();
            assertThatThrownBy(
                            () -> {
                                if (responses) {
                                    new OpenAIResponsesModelConnection(descriptor, NOOP);
                                } else {
                                    new OpenAICompletionsConnection(descriptor, NOOP);
                                }
                            })
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(invalid.getKey());
        }
    }

    @Test
    void completionsOverridesReachTheSdkOnce() throws Exception {
        Map<String, Object> extras =
                Map.of("model", "other", "max_completion_tokens", "42", "seed", 7);
        Map<String, Object> arguments =
                Map.of("max_completion_tokens", 1, "additional_kwargs", extras);
        JsonNode body = request(false, arguments);
        assertThat(body.path("model").textValue()).isEqualTo("other");
        assertThat(body.path("max_completion_tokens").intValue()).isEqualTo(42);
        assertThat(body.path("seed").intValue()).isEqualTo(7);
        JsonNode overridden = request(false, arguments, Map.of("max_completion_tokens", 7));
        assertThat(overridden.path("max_completion_tokens").intValue()).isEqualTo(7);
    }

    @Test
    void logProbabilitiesAreOnlyAvailableAsProviderExtras() throws Exception {
        for (String name : List.of("logprobs", "top_logprobs")) {
            assertThatThrownBy(() -> setup(false, Map.of(name, 1)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(name);
        }
        JsonNode body =
                request(
                        false,
                        Map.of("additional_kwargs", Map.of("logprobs", true, "top_logprobs", 3)));
        assertThat(body.path("logprobs").booleanValue()).isTrue();
        assertThat(body.path("top_logprobs").intValue()).isEqualTo(3);

        JsonNode perCall =
                request(
                        false,
                        Map.of("additional_kwargs", Map.of("seed", 7, "top_logprobs", 1)),
                        Map.of("logprobs", true, "top_logprobs", 3));
        assertThat(perCall.path("logprobs").booleanValue()).isTrue();
        assertThat(perCall.path("top_logprobs").intValue()).isEqualTo(3);
        assertThat(perCall.path("seed").intValue()).isEqualTo(7);
    }

    @Test
    void completionsUseOnlyReasoningEffort() throws Exception {
        assertThatThrownBy(() -> setup(false, Map.of("reasoning", Map.of("effort", "high"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reasoning");
        JsonNode body = request(false, Map.of("reasoning_effort", "high"));
        assertThat(body.path("reasoning_effort").textValue()).isEqualTo("high");
        assertThat(body.has("reasoning")).isFalse();
    }

    @Test
    void responsesSendAndReplaceTheEntireReasoningObject() throws Exception {
        Map<String, Object> options =
                Map.of("reasoning", Map.of("effort", "xhigh", "summary", "auto"));
        JsonNode body = request(true, options);
        assertThat(body.has("reasoning_effort")).isFalse();
        assertThat(body.path("reasoning").path("effort").textValue()).isEqualTo("xhigh");
        assertThat(body.path("reasoning").path("summary").textValue()).isEqualTo("auto");

        JsonNode overridden =
                request(true, options, Map.of("reasoning", Map.of("effort", "max")))
                        .path("reasoning");
        assertThat(overridden.path("effort").textValue()).isEqualTo("max");
        assertThat(overridden.has("summary")).isFalse();
    }

    @Test
    void responsesValidateReasoningInSetupExtrasAndCalls() {
        for (Object invalid :
                List.of(
                        "high",
                        Map.of("summary", "invalid"),
                        Map.of("effort", 1),
                        Map.of(1, "high"))) {
            Map<String, Object> options = Map.of("reasoning", invalid);
            assertThatThrownBy(() -> setup(true, options))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reasoning");
            assertThatThrownBy(() -> setup(true, Map.of("additional_kwargs", options)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reasoning");
            assertThatThrownBy(() -> request(true, Map.of(), options))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reasoning");
            // Validation errors must identify the option without echoing caller values.
            assertThatThrownBy(() -> setup(true, options))
                    .hasMessageNotContaining("invalid")
                    .hasMessageNotContaining("summary=")
                    .hasMessageNotContaining("effort=");
        }
    }

    @Test
    void responsesOverridesReachTheSdkOnce() throws Exception {
        JsonNode body =
                request(
                        true,
                        Map.of(
                                "instructions",
                                "first",
                                "reasoning",
                                Map.of("summary", "detailed"),
                                "additional_kwargs",
                                Map.of(
                                        "instructions",
                                        "second",
                                        "store",
                                        "true",
                                        "reasoning",
                                        Map.of("effort", "low"))));
        assertThat(body.path("instructions").textValue()).isEqualTo("second");
        assertThat(body.path("reasoning").path("effort").textValue()).isEqualTo("low");
        assertThat(body.path("reasoning").has("summary")).isFalse();
        assertStore(body, true);

        Map<String, Object> extras =
                Map.of("metadata", Map.of("tag", "setup"), "truncation", "auto");
        JsonNode perCall =
                request(
                        true,
                        Map.of("additional_kwargs", extras),
                        Map.of("metadata", Map.of("tag", "call")));
        assertThat(perCall.path("metadata").path("tag").textValue()).isEqualTo("call");
        assertThat(perCall.path("truncation").textValue()).isEqualTo("auto");
    }

    private static void assertStore(JsonNode body, boolean expected) {
        JsonNode store = body.path("store");
        assertThat(store.isBoolean()).as("store is a JSON boolean").isTrue();
        assertThat(store.booleanValue()).isEqualTo(expected);
    }

    private static void assertTemperature(JsonNode body, double expected) {
        JsonNode temperature = body.path("temperature");
        assertThat(temperature.isNumber()).as("temperature is a JSON number").isTrue();
        assertThat(temperature.doubleValue()).isEqualTo(expected);
    }

    private static void assertOutputLimit(JsonNode body, long expected) {
        assertThat(body.has("max_tokens")).isFalse();
        JsonNode limit = body.get("max_output_tokens");
        assertThat(limit).isNotNull();
        assertThat(limit.isIntegralNumber()).as("max_output_tokens is a JSON integer").isTrue();
        assertThat(limit.longValue()).isEqualTo(expected);
    }
}
