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

package org.apache.flink.agenticstreams.integrations.chatmodels.anthropic;

import com.anthropic.core.ClientOptions;
import com.anthropic.core.ObjectMappers;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.Timeout;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.Model;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RedactedThinkingBlock;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.anthropic.models.messages.ThinkingBlock;
import com.anthropic.models.messages.Usage;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.ReasoningBlock;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Tests for Anthropic request construction, structured output and response conversion. */
class AnthropicChatModelConnectionTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    @Test
    void testDurationTimeout() throws Exception {
        for (Object value : List.of(Duration.ofMillis(1500), "1500 ms", "PT1.5S", 1500)) {
            ResourceDescriptor descriptor =
                    ResourceDescriptor.Builder.newBuilder(
                                    AnthropicChatModelConnection.class.getName())
                            .addInitialArgument("api_key", "test-key")
                            .addInitialArgument("timeout", value)
                            .build();
            descriptor =
                    MAPPER.readValue(
                            MAPPER.writeValueAsString(descriptor), ResourceDescriptor.class);
            AnthropicChatModelConnection connection =
                    new AnthropicChatModelConnection(descriptor, NOOP);
            try {
                assertThat(connection)
                        .extracting("client")
                        .extracting("clientOptions")
                        .satisfies(
                                options ->
                                        assertThat(((ClientOptions) options).timeout().request())
                                                .isEqualTo(Duration.ofMillis(1500)));
            } finally {
                connection.close();
            }
        }
    }

    @Test
    void testTimeoutBoundaries() {
        for (Map.Entry<Duration, Duration> entry :
                Map.of(
                                Duration.ZERO,
                                Duration.ZERO,
                                Duration.ofNanos(1000),
                                Duration.ofMillis(1),
                                Duration.ofMillis(Integer.MAX_VALUE),
                                Duration.ofMillis(Integer.MAX_VALUE))
                        .entrySet()) {
            ResourceDescriptor descriptor =
                    ResourceDescriptor.Builder.newBuilder(
                                    AnthropicChatModelConnection.class.getName())
                            .addInitialArgument("api_key", "test-key")
                            .addInitialArgument("timeout", entry.getKey())
                            .build();
            AnthropicChatModelConnection connection =
                    new AnthropicChatModelConnection(descriptor, NOOP);
            try {
                assertThat(connection)
                        .extracting("client")
                        .extracting("clientOptions")
                        .satisfies(
                                options -> {
                                    Timeout timeout = ((ClientOptions) options).timeout();
                                    assertThat(timeout.connect()).isEqualTo(entry.getValue());
                                    assertThat(timeout.read()).isEqualTo(entry.getValue());
                                    assertThat(timeout.write()).isEqualTo(entry.getValue());
                                    assertThat(timeout.request()).isEqualTo(entry.getValue());
                                });
            } finally {
                connection.close();
            }
        }
    }

    @Test
    void testInvalidTimeout() {
        for (Object value :
                List.of("-1 ms", "1 ns", Duration.ofMillis((long) Integer.MAX_VALUE + 1))) {
            ResourceDescriptor descriptor =
                    ResourceDescriptor.Builder.newBuilder(
                                    AnthropicChatModelConnection.class.getName())
                            .addInitialArgument("api_key", "test-key")
                            .addInitialArgument("timeout", value)
                            .build();
            assertThatThrownBy(() -> new AnthropicChatModelConnection(descriptor, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timeout");
        }
    }

    private static ResourceDescriptor descriptor() {
        return new ResourceDescriptor(
                AnthropicChatModelConnection.class.getName(), Map.of("api_key", "test-key"));
    }

    private static AnthropicChatModelConnection connection() {
        return new AnthropicChatModelConnection(descriptor(), NOOP);
    }

    @Test
    void rejectsInvalidConnectionOptions() {
        for (Object retries : List.of(-1, 1.5, true, (long) Integer.MAX_VALUE + 1)) {
            assertInvalidConnectionOption("max_retries", retries);
        }
        assertInvalidConnectionOption("default_query", Map.of("route", 1));
        assertInvalidConnectionOption("default_query", Map.of(1, "route"));
        assertInvalidConnectionOption("base_url", " ");
        assertInvalidConnectionOption("base_url", 42);
        assertInvalidConnectionOption("default_headers", "X-Gateway: test");
        assertInvalidConnectionOption("default_headers", Map.of(1, "test"));
        assertInvalidConnectionOption("default_headers", Map.of("X-Gateway", 42));
        assertInvalidConnectionOption("default_headers", Map.of("bad name", "test"));
        assertInvalidConnectionOption("default_headers", Map.of("X-Gateway", "a\r\nb"));
        assertInvalidConnectionOption("default_headers", Map.of("X-Id", "a", "x-id", "b"));
        assertInvalidConnectionOption("api_key", " ");
        assertInvalidConnectionOption("api_key", 42);
        assertInvalidConnectionOption("model", CAPABLE_MODEL);
        assertInvalidConnectionOption("max_retry", 2);
    }

    private static void assertInvalidConnectionOption(String key, Object value) {
        Map<String, Object> args = new HashMap<>(descriptor().getInitialArguments());
        args.put(key, value);
        ResourceDescriptor input =
                new ResourceDescriptor(AnthropicChatModelConnection.class.getName(), args);
        assertThatThrownBy(() -> new AnthropicChatModelConnection(input, NOOP))
                .as("%s = %s", key, value)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void validationErrorsNeverEchoSecretValuesOrCauses() {
        String secret = "{{SECRET_4b7n1p9c}}";
        for (Map.Entry<String, Object> invalid :
                List.<Map.Entry<String, Object>>of(
                        Map.entry("timeout", secret),
                        Map.entry("max_retries", secret),
                        Map.entry("default_headers", Map.of("X-Key", secret + "\n")),
                        Map.entry("default_headers", Map.of("bad name", secret)),
                        Map.entry("api_keey", secret))) {
            Map<String, Object> args = new HashMap<>(descriptor().getInitialArguments());
            args.put(invalid.getKey(), invalid.getValue());
            ResourceDescriptor input =
                    new ResourceDescriptor(AnthropicChatModelConnection.class.getName(), args);
            Throwable error = catchThrowable(() -> new AnthropicChatModelConnection(input, NOOP));
            assertThat(error)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(invalid.getKey())
                    .hasMessageNotContaining(secret);
            Throwable cause = error.getCause();
            while (cause != null) {
                assertThat(cause.getMessage()).doesNotContain(secret);
                cause = cause.getCause();
            }
        }
    }

    private static HttpServer messagesServer(HttpHandler capture) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/proxy/v1/messages",
                exchange -> {
                    capture.handle(exchange);
                    byte[] response =
                            ("{\"id\":\"msg_test\",\"type\":\"message\",\"role\":\"assistant\","
                                            + "\"model\":\"claude-sonnet-4-6\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
                                            + "\"stop_reason\":\"end_turn\",\"stop_sequence\":null,"
                                            + "\"usage\":{\"input_tokens\":3,\"output_tokens\":1}}")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    try (OutputStream stream = exchange.getResponseBody()) {
                        stream.write(response);
                    }
                });
        return server;
    }

    @Test
    void sendsOneOutputConfigAndStrictToolsToTheConfiguredEndpoint() throws Exception {
        AtomicReference<byte[]> body = new AtomicReference<>();
        AtomicReference<Headers> headers = new AtomicReference<>();
        HttpServer server =
                messagesServer(
                        exchange -> {
                            headers.set(exchange.getRequestHeaders());
                            body.set(exchange.getRequestBody().readAllBytes());
                        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/proxy";
        ResourceDescriptor input =
                new ResourceDescriptor(
                        AnthropicChatModelConnection.class.getName(),
                        Map.of("api_key", "test-key", "base_url", url, "max_retries", 0));
        AnthropicChatModelConnection connection = new AnthropicChatModelConnection(input, NOOP);
        server.start();
        try {
            Map<String, Object> params = paramsWithModel("claude-sonnet-4-6");
            params.put("strict_tools", true);
            params.put("effort", "high");
            params.put("cache_control", Map.of("type", "ephemeral"));
            ChatResult result =
                    connection.chat(userMessage(), List.of(new StubTool()), params, Answer.class);
            assertThat(result.getText()).isEqualTo("ok");
        } finally {
            connection.close();
            server.stop(0);
        }
        assertThat(headers.get().get("anthropic-version")).containsExactly("2026-10-21");
        JsonNode json =
                MAPPER.reader()
                        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .readTree(body.get());
        assertThat(json.at("/output_config/effort").asText()).isEqualTo("high");
        assertThat(json.at("/output_config/format/type").asText()).isEqualTo("json_schema");
        assertThat(json.at("/tools/0/strict").asBoolean()).isTrue();
        assertThat(json.at("/tools/0/input_schema/type").asText()).isEqualTo("object");
        assertThat(json.at("/tools/0/input_schema/additionalProperties").asBoolean(true)).isFalse();
        assertThat(json.at("/cache_control/type").asText()).isEqualTo("ephemeral");
        assertThat(json.has("temperature")).isFalse();
        assertThat(json.has("top_p")).isFalse();
        assertThat(json.has("top_k")).isFalse();
        assertThat(json.has("effort")).isFalse();
    }

    @Test
    void sendsConnectionHeadersOncePerRequestAndPassesThroughLegacyBodyFields() throws Exception {
        AtomicReference<Headers> headers = new AtomicReference<>();
        AtomicReference<JsonNode> body = new AtomicReference<>();
        HttpServer server =
                messagesServer(
                        exchange -> {
                            headers.set(exchange.getRequestHeaders());
                            body.set(MAPPER.readTree(exchange.getRequestBody()));
                        });
        String yaml =
                "name: conn\nclazz: anthropic\ntype: java\napi_key: test-key\nmax_retries: 0\n"
                        + "base_url: http://127.0.0.1:"
                        + server.getAddress().getPort()
                        + "/proxy\n"
                        + "default_headers:\n  X-Gateway: test\n  Anthropic-Version: '2023-06-01'\n";
        DescriptorSpec spec =
                new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
        ResourceDescriptor input =
                YamlLoader.buildDescriptor(spec, ResourceType.CHAT_MODEL_CONNECTION);
        AnthropicChatModelConnection connection = new AnthropicChatModelConnection(input, NOOP);
        server.start();
        try {
            Map<String, Object> params = params();
            params.putAll(Map.of("temperature", 0.3, "top_p", 0.9, "top_k", 10));
            connection.chat(userMessage(), List.of(), params);
            assertThat(headers.get().get("anthropic-version")).containsExactly("2023-06-01");
            assertThat(headers.get().get("X-Gateway")).containsExactly("test");
            assertThat(body.get().has("default_headers")).isFalse();
            assertThat(body.get().path("temperature").asDouble()).isEqualTo(0.3);
            assertThat(body.get().path("top_p").asDouble()).isEqualTo(0.9);
            assertThat(body.get().path("top_k").asInt()).isEqualTo(10);

            connection.chat(userMessage(), List.of(), params());
            assertThat(headers.get().get("anthropic-version")).containsExactly("2023-06-01");
            assertThat(headers.get().get("X-Gateway")).containsExactly("test");
            assertThat(body.get().has("temperature")).isFalse();
            assertThat(body.get().has("top_p")).isFalse();
            assertThat(body.get().has("top_k")).isFalse();
        } finally {
            connection.close();
            server.stop(0);
        }
    }

    @Test
    void httpOptionsAndBodyFieldsAreRequestLocal() throws Exception {
        AtomicReference<Headers> headers = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        AtomicReference<JsonNode> body = new AtomicReference<>();
        HttpServer server =
                messagesServer(
                        exchange -> {
                            headers.set(exchange.getRequestHeaders());
                            query.set(exchange.getRequestURI().getQuery());
                            body.set(MAPPER.readTree(exchange.getRequestBody()));
                        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/proxy";
        var descriptor =
                new ResourceDescriptor(
                        AnthropicChatModelConnection.class.getName(),
                        Map.of(
                                "api_key",
                                "test-key",
                                "base_url",
                                url,
                                "max_retries",
                                0,
                                "timeout",
                                "10 s",
                                "default_headers",
                                Map.of("X-Route", "default", "X-Keep", "yes"),
                                "default_query",
                                Map.of("route", "default", "keep", "yes")));
        var client = AnthropicChatModelConnection.createClient(descriptor);
        var transport = spy(client.options().httpClient());
        var connection =
                new AnthropicChatModelConnection(
                        descriptor,
                        NOOP,
                        client.withOptions(options -> options.httpClient(transport)));
        var setup =
                new AnthropicChatModelSetup(
                        new ResourceDescriptor(
                                AnthropicChatModelSetup.class.getName(),
                                Map.of(
                                        "connection",
                                        "conn",
                                        "extra_headers",
                                        Map.of("X-Route", "ignored"),
                                        "extra_query",
                                        Map.of("route", "setup", "local", "yes"),
                                        "timeout",
                                        "5 s",
                                        "additional_kwargs",
                                        Map.of(
                                                "extra_headers",
                                                Map.of("X-Route", "setup", "X-Local", "yes"),
                                                "extra_body",
                                                Map.of("custom", "literal"),
                                                "custom",
                                                Map.of("nested", List.of(1))))),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        server.start();
        try {
            setup.open();
            setup.chat(
                    ChatRequest.builder()
                            .messages(userMessage())
                            .promptArgs(null)
                            .tools(List.of())
                            .modelParams(
                                    Map.of(
                                            "extra_headers",
                                            Map.of("x-route", "call"),
                                            "extra_query",
                                            Map.of("route", "call"),
                                            "timeout",
                                            0,
                                            "custom",
                                            Map.of("nested", List.of(2))))
                            .build());
            assertThat(headers.get().get("X-Route")).containsExactly("call");
            assertThat(headers.get().getFirst("X-Keep")).isEqualTo("yes");
            assertThat(headers.get().getFirst("X-Local")).isNull();
            assertThat(query.get().split("&")).containsExactlyInAnyOrder("route=call", "keep=yes");
            assertThat(body.get().at("/custom/nested/0").asInt()).isEqualTo(2);
            assertThat(body.get().at("/extra_body/custom").asText()).isEqualTo("literal");
            assertThat(body.get().has("extra_headers")).isFalse();
            assertThat(body.get().has("extra_query")).isFalse();
            assertThat(body.get().has("timeout")).isFalse();

            Map<String, Object> cleared = new HashMap<>();
            cleared.put("extra_headers", null);
            cleared.put("extra_query", null);
            cleared.put("timeout", null);
            setup.chat(
                    ChatRequest.builder()
                            .messages(userMessage())
                            .promptArgs(null)
                            .tools(List.of())
                            .modelParams(cleared)
                            .build());
            assertThat(headers.get().get("X-Route")).containsExactly("default");
            assertThat(query.get().split("&"))
                    .containsExactlyInAnyOrder("route=default", "keep=yes");

            setup.chat(
                    ChatRequest.builder()
                            .messages(userMessage())
                            .promptArgs(null)
                            .tools(List.of())
                            .build());
            assertThat(headers.get().get("X-Route")).containsExactly("setup");
            assertThat(headers.get().getFirst("X-Local")).isEqualTo("yes");
            assertThat(query.get().split("&"))
                    .containsExactlyInAnyOrder("route=setup", "keep=yes", "local=yes");
            assertThat(body.get().at("/custom/nested/0").asInt()).isEqualTo(1);

            var options = ArgumentCaptor.forClass(RequestOptions.class);
            verify(transport, times(3)).execute(any(), options.capture());
            assertThat(options.getAllValues())
                    .extracting(o -> o.timeout().orElseThrow().read())
                    .containsExactly(Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(5));
        } finally {
            connection.close();
            client.close();
            server.stop(0);
        }
    }

    @Test
    void sdkRetriesRespectZeroAndDefaultToTheSdkLimit() throws Exception {
        for (Integer retries : Arrays.asList(null, 0, 1)) {
            String yaml =
                    "name: conn\nclazz: anthropic\ntype: java\napi_key: test-key\n"
                            + (retries == null ? "" : "max_retries: " + retries);
            DescriptorSpec spec =
                    new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
            ResourceDescriptor descriptor =
                    YamlLoader.buildDescriptor(spec, ResourceType.CHAT_MODEL_CONNECTION);
            assertThat(descriptor.getClazz())
                    .isEqualTo(AnthropicChatModelConnection.class.getName());
            AnthropicChatModelConnection connection =
                    new AnthropicChatModelConnection(descriptor, NOOP);
            try {
                assertThat(connection)
                        .extracting("client")
                        .extracting("clientOptions")
                        .satisfies(
                                options ->
                                        assertThat(((ClientOptions) options).maxRetries())
                                                .isEqualTo(retries == null ? 2 : retries));
            } finally {
                connection.close();
            }
        }
    }

    private static Map<String, Object> params() {
        Map<String, Object> params = new HashMap<>();
        params.put("max_tokens", 256);
        params.put("model", "claude-sonnet-4-20250514");
        return params;
    }

    private static List<ChatMessage> userMessage() {
        return List.of(new ChatMessage(MessageRole.USER, "hi"));
    }

    /** An assistant response carrying a single text block. */
    private static Message textResponse(String text) {
        return textResponse(text, Optional.empty());
    }

    private static Message textResponse(String text, Optional<StopReason> stopReason) {
        Usage usage =
                Usage.builder()
                        .inputTokens(1)
                        .outputTokens(1)
                        .cacheCreation(Optional.empty())
                        .cacheCreationInputTokens(Optional.empty())
                        .cacheReadInputTokens(Optional.empty())
                        .inferenceGeo(Optional.empty())
                        .outputTokensDetails(Optional.empty())
                        .speed(Optional.empty())
                        .serverToolUse(Optional.empty())
                        .serviceTier(Optional.empty())
                        .build();
        return Message.builder()
                .id("msg_test")
                .model(Model.of("claude-sonnet-4-20250514"))
                .addContent(TextBlock.builder().text(text).citations(Optional.empty()).build())
                .container(Optional.empty())
                .diagnostics(Optional.empty())
                .stopDetails(Optional.empty())
                .stopReason(stopReason)
                .stopSequence(Optional.empty())
                .usage(usage)
                .build();
    }

    @ParameterizedTest
    @MethodSource("anthropicFinishReasons")
    @DisplayName("Anthropic response records a finish reason for the shared chat action")
    void testResponseRecordsFinishReason(StopReason stopReason, String expectedFinishReason) {
        ChatResult response =
                AnthropicChatUtils.convertResponse(
                        textResponse("partial", Optional.of(stopReason)), CAPABLE_MODEL);
        assertThat(response.getFinishReason()).isEqualTo(expectedFinishReason);
    }

    private static Stream<Arguments> anthropicFinishReasons() {
        return Stream.of(
                Arguments.of(StopReason.MAX_TOKENS, "length"),
                Arguments.of(StopReason.END_TURN, "end_turn"));
    }

    @Test
    @DisplayName("Anthropic response without a stop reason keeps the existing metadata shape")
    void testResponseOmitsFinishReasonWhenAbsent() {
        ChatResult response =
                AnthropicChatUtils.convertResponse(textResponse("complete"), CAPABLE_MODEL);
        assertThat(response.getText()).isEqualTo("complete");
        assertThat(response.getFinishReason()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName(
            "Nested reasoning metadata can be restored on Flink 1.20, which adds entries to the map")
    void testNestedReasoningMetadataIsMutable() {
        Message response =
                textResponse("answer").toBuilder()
                        .addContent(
                                ThinkingBlock.builder().thinking("why").signature("sig").build())
                        .addContent(RedactedThinkingBlock.builder().data("opaque").build())
                        .build();

        List<ContentBlock> blocks =
                AnthropicChatUtils.convertResponse(response, CAPABLE_MODEL).getBlocks();

        assertThat(blocks).hasSize(3);
        for (ContentBlock block : blocks.subList(1, 3)) {
            block.getMetadata()
                    .values()
                    .forEach(nested -> ((Map<String, Object>) nested).put("added", 1));
        }
    }

    @Test
    @DisplayName("null model parameters fail before the provider is invoked")
    void testNullModelParamsAreRejected() {
        assertThatThrownBy(() -> connection().buildRequest(userMessage(), List.of(), null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
    }

    @Test
    void rejectsFractionalTokenLimit() {
        Map<String, Object> params = params();
        params.put("max_tokens", 2.5);
        assertThatThrownBy(() -> connection().buildRequest(userMessage(), List.of(), params, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_tokens");
    }

    @Test
    @DisplayName("request build failures surface as a wrapped RuntimeException")
    void testBuildFailureIsWrapped() {
        // Missing max_tokens fails the SDK builder before any client call.
        assertThatThrownBy(
                        () ->
                                connection()
                                        .chat(
                                                userMessage(),
                                                List.of(),
                                                Map.of("model", "claude-sonnet-4-20250514")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed to call Anthropic messages API.")
                .hasRootCauseInstanceOf(IllegalStateException.class);
    }

    // ---------------------------------------------------------------------------------------
    // Native structured output
    // ---------------------------------------------------------------------------------------

    private static final String CAPABLE_MODEL = "claude-sonnet-4-5";

    /**
     * A model the provider does not document native structured-output support for, predating the
     * cutoff.
     */
    private static final String INCAPABLE_MODEL = "claude-sonnet-4-20250514";

    /**
     * The models the provider documents native structured-output support for, in the order the
     * connection lists them: the exact-matched names first, then the prefix-matched aliases.
     * Mirroring that order keeps the two lists comparable side by side, so a name added to one and
     * not the other stands out.
     */
    private static Stream<String> capableModels() {
        return Stream.of(
                "claude-opus-4-6",
                "claude-opus-4-7",
                "claude-opus-4-8",
                "claude-opus-5",
                "claude-sonnet-4-6",
                "claude-sonnet-5",
                "claude-fable-5",
                "claude-mythos-5",
                "claude-mythos-preview",
                "claude-opus-4-5",
                "claude-sonnet-4-5",
                "claude-haiku-4-5");
    }

    /**
     * Names that must not be treated as capable. {@code claude-opus-4-1-20250805} and {@code
     * claude-opus-4} are the reason the alias prefixes retain their minor version: truncating
     * {@code claude-opus-4-5} to {@code claude-opus-4} would admit both.
     *
     * <p>The empty name is reachable — a blank configured model survives the blank-check in the
     * request builder and arrives here unchanged — and it is the shortest name the predicate has to
     * answer for, so a rewrite that indexes into the name rather than matching it whole breaks on
     * it.
     */
    private static Stream<String> incapableModels() {
        return Stream.of(
                "claude-opus-4-1-20250805",
                "claude-opus-4",
                "claude-sonnet-4-20250514",
                "claude-3-5-sonnet-latest",
                "");
    }

    /** A representative POJO output schema. */
    public static class Answer {
        public String verdict;
    }

    /** A polymorphic member, which the derived schema states as a discriminated union. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Dog.class, name = "dog"),
        @JsonSubTypes.Type(value = Cat.class, name = "cat")
    })
    public abstract static class Pet {}

    /** One arm of the {@link Pet} union. */
    public static class Dog extends Pet {
        public String bark;
    }

    /** The other arm of the {@link Pet} union. */
    public static class Cat extends Pet {
        public String meow;
    }

    /** Holds a polymorphic member. */
    public static class Owner {
        public String verdict;
        public Pet pet;
    }

    /**
     * Output schema fixture whose enum constants are deserialized from values other than their
     * names, one through {@code @JsonProperty} on the constants and one through a
     * {@code @JsonValue} method.
     */
    public static class Ticket {
        public Status status;
        public Phase phase;
    }

    /** Enum constants deserialized from their {@code @JsonProperty} values. */
    public enum Status {
        @JsonProperty("in-progress")
        IN_PROGRESS,
        @JsonProperty("done")
        DONE
    }

    /** Enum constants deserialized from their {@code @JsonValue} method. */
    public enum Phase {
        STARTED("started"),
        FINISHED("finished");

        private final String wire;

        Phase(String wire) {
            this.wire = wire;
        }

        @JsonValue
        public String wire() {
            return wire;
        }
    }

    /** Output schema fixture with an {@code Optional} field and a nested object. */
    public static class Draft {
        public String title;
        public Optional<String> note;
        public Answer answer;
    }

    /** Output schema fixture with a {@code Map} field, whose keys are not known in advance. */
    public static class Tally {
        public String label;
        public Map<String, Integer> counts;
    }

    /** Output schema fixture with a {@code JsonNode} field, which holds any JSON value. */
    public static class Note {
        public String title;
        public JsonNode body;
    }

    private static Map<String, Object> paramsWithModel(String model) {
        Map<String, Object> params = params();
        params.put("model", model);
        return params;
    }

    private static MessageCreateParams build(String model, Object outputSchema) {
        return connection()
                .buildRequest(userMessage(), List.of(), paramsWithModel(model), outputSchema);
    }

    /** The property names of the JSON schema the request carries, or empty when it carries none. */
    private static Set<String> nativeSchemaProperties(MessageCreateParams built) {
        return built.outputConfig()
                .flatMap(OutputConfig::format)
                .map(format -> format.schema()._additionalProperties())
                .map(schema -> schema.get("properties"))
                .map(properties -> MAPPER.convertValue(properties, MAP_TYPE).keySet())
                .orElse(Set.of());
    }

    /** The JSON Schema the request carries, as a JSON tree. */
    private static JsonNode nativeSchema(MessageCreateParams built) {
        return ObjectMappers.jsonMapper()
                .valueToTree(
                        built.outputConfig().flatMap(OutputConfig::format).orElseThrow().schema());
    }

    private static List<String> textValues(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asText()));
        return values;
    }

    /** The JSON Schema the request carries, as the SDK holds it on the output config. */
    private static String nativeSchemaPayload(MessageCreateParams built) {
        return built.outputConfig()
                .flatMap(OutputConfig::format)
                .map(format -> format.schema()._additionalProperties().toString())
                .orElseThrow();
    }

    @Test
    @DisplayName("a POJO schema is sent as output_config")
    void testNativeSchemaApplied() {
        MessageCreateParams built = build(CAPABLE_MODEL, Answer.class);

        // Asserting the property name rather than mere presence: an output_config built from the
        // wrong class, or from an empty placeholder, would still be present.
        assertThat(nativeSchemaProperties(built)).containsExactly("verdict");
    }

    @Test
    @DisplayName("no output_config is sent when no schema is supplied")
    void testNativeSchemaNotAppliedWithoutSchema() {
        assertThat(build(CAPABLE_MODEL, null).outputConfig()).isEmpty();
    }

    @Test
    @DisplayName("The query evaluates the request model")
    void queryEvaluatesRequestModel() {
        AnthropicChatModelConnection connection = connection();

        assertThat(support(connection, paramsWithModel(null)))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(support(connection, paramsWithModel("   ")))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(support(connection, paramsWithModel(INCAPABLE_MODEL)))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    private static NativeStructuredOutputSupport support(
            AnthropicChatModelConnection connection, Map<String, Object> modelParams) {
        return connection.supportsNativeStructuredOutput(Answer.class, List.of(), modelParams);
    }

    private static NativeStructuredOutputSupport supportFor(String model) {
        // A null request model reaches the capability check unresolved.
        AnthropicChatModelConnection connection =
                new AnthropicChatModelConnection(
                        ResourceDescriptor.Builder.newBuilder(
                                        AnthropicChatModelConnection.class.getName())
                                .addInitialArgument("api_key", "test-key")
                                .build(),
                        NOOP);
        return support(connection, paramsWithModel(model));
    }

    @Test
    @DisplayName("a schema that is not a Class keeps the prompt fallback")
    void testNonClassSchemaKeepsFallback() {
        // The RowTypeInfo case arrives wrapped rather than as a Class; anything but a Class has no
        // native translation and must degrade rather than fail.
        assertThat(build(CAPABLE_MODEL, "not-a-class").outputConfig()).isEmpty();
    }

    @Test
    @DisplayName("a schema reaching a Map or a JsonNode keeps the prompt fallback")
    void testOpenObjectSchemaKeepsFallback() {
        for (Class<?> schema : List.of(Tally.class, Note.class)) {
            assertThat(build(CAPABLE_MODEL, schema).outputConfig())
                    .as(schema.getSimpleName())
                    .isEmpty();
            assertThat(
                            connection()
                                    .supportsNativeStructuredOutput(
                                            schema, List.of(), paramsWithModel(CAPABLE_MODEL)))
                    .as(schema.getSimpleName())
                    .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
        }
    }

    @Test
    @DisplayName("the native path adds no anthropic-beta header")
    void strictToolsAndNativeFormatDoNotNeedABetaHeader() {
        Map<String, Object> params = paramsWithModel(CAPABLE_MODEL);
        params.put("strict_tools", true);
        MessageCreateParams request =
                connection()
                        .buildRequest(userMessage(), List.of(new StubTool()), params, Answer.class);
        assertThat(request._additionalHeaders().names()).doesNotContain("anthropic-beta");
    }

    @ParameterizedTest
    @MethodSource("capableModels")
    @DisplayName("every documented model is recommended native")
    void testCapableModelsAreRecommendedNative(String model) {
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @ParameterizedTest
    @NullSource
    @MethodSource("incapableModels")
    @DisplayName("an undocumented model is feasible but not recommended")
    void testIncapableModelsAreFeasibleOnly(String model) {
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @Test
    @DisplayName("an alias prefix also matches the dated snapshot behind it")
    void testAliasPrefixMatchesDatedSnapshot() {
        // The three 4.5-generation names are aliases, so a request may carry the snapshot instead.
        // Converting the prefixes to exact matches would still satisfy the capable-models test.
        assertThat(supportFor("claude-sonnet-4-5-20250929"))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @Test
    @DisplayName("an alias prefix does not match a longer minor version")
    void testAliasPrefixDoesNotMatchLongerMinorVersion() {
        // A dated snapshot continues the alias with a "-" separator. A name that extends the
        // alias without one is a different minor version, whose capability is not the alias's to
        // answer for.
        assertThat(supportFor("claude-sonnet-4-50"))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @Test
    @DisplayName("a polymorphic member is sent as a discriminated union")
    void testPolymorphicMemberSchemaIsSent() {
        // Jackson renders this member as an object declaring no properties, while the schema
        // generator derives the full union the provider accepts. Reading a Jackson-rendered schema
        // here would refuse
        // a request that works.
        assertThat(nativeSchemaPayload(build(CAPABLE_MODEL, Owner.class)))
                .contains("bark={type=string}")
                .contains("meow={type=string}")
                .contains("kind={const=dog}");
    }

    @Test
    @DisplayName("the derived schema lists enum constants the way Jackson deserializes them")
    void derivedSchemaFollowsJacksonEnumValues() throws Exception {
        JsonNode properties = nativeSchema(build(CAPABLE_MODEL, Ticket.class)).path("properties");

        // Structured outputs confine the model to the listed values, so each has to deserialize
        // into the enum. Listed by constant name instead, a plain mapper refuses every value the
        // schema allows.
        List<Status> statuses = new ArrayList<>();
        for (JsonNode value : properties.path("status").path("enum")) {
            statuses.add(MAPPER.treeToValue(value, Status.class));
        }
        assertThat(statuses).containsExactlyInAnyOrder(Status.values());

        List<Phase> phases = new ArrayList<>();
        for (JsonNode value : properties.path("phase").path("enum")) {
            phases.add(MAPPER.treeToValue(value, Phase.class));
        }
        assertThat(phases).containsExactlyInAnyOrder(Phase.values());
    }

    @Test
    @DisplayName("the derived schema requires every field and forbids extras at every level")
    void derivedSchemaRequiresEveryFieldAndForbidsExtras() {
        JsonNode schema = nativeSchema(build(CAPABLE_MODEL, Draft.class));

        // A response can neither drop a declared field nor add an undeclared one; the Optional
        // field is required too and admits null instead.
        assertThat(textValues(schema.path("required")))
                .containsExactlyInAnyOrder("title", "note", "answer");
        assertThat(textValues(schema.path("properties").path("note").path("type")))
                .contains("null");
        assertThat(schema.path("additionalProperties").asBoolean(true)).isFalse();
        JsonNode answer = schema.path("properties").path("answer");
        assertThat(textValues(answer.path("required"))).containsExactly("verdict");
        assertThat(answer.path("additionalProperties").asBoolean(true)).isFalse();
    }

    @Test
    void callerFormatWinsAndKeepsEffort() {
        Map<String, Object> params = paramsWithModel(CAPABLE_MODEL);
        Map<String, Object> format =
                Map.of("type", "json_schema", "schema", Map.of("title", "user"));
        params.put("output_config", Map.of("format", format));
        params.put("effort", "high");

        assertThat(support(connection(), params))
                .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
        MessageCreateParams request =
                connection().buildRequest(userMessage(), List.of(), params, Answer.class);
        JsonNode config =
                ObjectMappers.jsonMapper().valueToTree(request.outputConfig().orElseThrow());
        assertThat(config.get("format")).isEqualTo(MAPPER.valueToTree(format));
        assertThat(config.path("effort").asText()).isEqualTo("high");
        assertThat(request._additionalBodyProperties()).doesNotContainKey("output_config");
    }

    @ParameterizedTest
    @MethodSource("effortOptions")
    void effortCoexistsWithNativeFormat(Map<String, Object> options) {
        Map<String, Object> params = paramsWithModel(CAPABLE_MODEL);
        params.putAll(options);
        assertThat(support(connection(), params))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        MessageCreateParams request =
                connection().buildRequest(userMessage(), List.of(), params, Answer.class);
        assertThat(nativeSchemaProperties(request)).containsExactly("verdict");
        JsonNode config =
                ObjectMappers.jsonMapper().valueToTree(request.outputConfig().orElseThrow());
        assertThat(config.path("effort").asText()).isEqualTo("high");
        assertThat(request._additionalBodyProperties())
                .doesNotContainKeys("effort", "output_config");
    }

    private static Stream<Map<String, Object>> effortOptions() {
        return Stream.of(
                Map.of("effort", "high"), Map.of("output_config", Map.of("effort", "high")));
    }

    @Test
    void effortSurvivesPromptFallbackWithoutChangingCallerConfig() {
        Map<String, Object> supplied = Map.of("effort", "low", "custom", true);
        Map<String, Object> params = paramsWithModel(CAPABLE_MODEL);
        params.put("output_config", supplied);
        params.put("effort", "high");
        MessageCreateParams request =
                connection().buildRequest(userMessage(), List.of(), params, Tally.class);
        JsonNode config =
                ObjectMappers.jsonMapper().valueToTree(request.outputConfig().orElseThrow());
        assertThat(config.path("effort").asText()).isEqualTo("high");
        assertThat(config.path("custom").asBoolean()).isTrue();
        assertThat(config.has("format")).isFalse();
        assertThat(supplied).containsEntry("effort", "low");
    }

    @Test
    void stopSequencesAreSentOnce() {
        Map<String, Object> params = params();
        params.put("stop_sequences", List.of("B"));
        MessageCreateParams request =
                connection().buildRequest(userMessage(), List.of(), params, null);
        assertThat(request.stopSequences()).hasValue(List.of("B"));
        assertThat(request._additionalBodyProperties()).doesNotContainKey("stop_sequences");
    }

    @Test
    @DisplayName("the three-argument chat forwards its arguments and no output schema")
    void testThreeArgChatForwardsNoSchema() {
        // Existing framework callers reach the connection through the three-argument overload. It
        // has to keep forwarding no schema: a non-null argument here would switch every capable
        // model to native structured output without any caller asking for it. The other three
        // arguments have to arrive unchanged, since dropping any of them is silent - the request
        // still builds, just without the caller's tools or model parameters. Overriding the
        // four-argument overload is what makes the forwarded values observable without a network
        // call, since the real one issues the request.
        Object notCalled = new Object();
        AtomicReference<Object> forwardedSchema = new AtomicReference<>(notCalled);
        AtomicReference<List<ChatMessage>> forwardedMessages = new AtomicReference<>();
        AtomicReference<List<Tool>> forwardedTools = new AtomicReference<>();
        AtomicReference<Map<String, Object>> forwardedParams = new AtomicReference<>();
        AnthropicChatModelConnection connection =
                new AnthropicChatModelConnection(descriptor(), NOOP) {
                    @Override
                    public ChatResult chat(
                            List<ChatMessage> messages,
                            List<Tool> tools,
                            Map<String, Object> modelParams,
                            Object outputSchema) {
                        forwardedSchema.set(outputSchema);
                        forwardedMessages.set(messages);
                        forwardedTools.set(tools);
                        forwardedParams.set(modelParams);
                        return new ChatResult(ChatMessage.assistant(""));
                    }
                };

        List<ChatMessage> messages = userMessage();
        List<Tool> tools = List.of(new StubTool());
        Map<String, Object> modelParams = params();
        connection.chat(messages, tools, modelParams);

        assertThat(forwardedSchema.get()).isNotSameAs(notCalled);
        assertThat(forwardedSchema.get()).isNull();
        assertThat(forwardedMessages.get()).isSameAs(messages);
        assertThat(forwardedTools.get()).isSameAs(tools);
        assertThat(forwardedParams.get()).isSameAs(modelParams);
    }

    /** Model params on {@code model}, optionally carrying a caller-supplied output_config. */
    private static Map<String, Object> paramsWithCallerOutputConfig(
            String model, boolean supplied) {
        Map<String, Object> params = paramsWithModel(model);
        if (supplied) {
            params.put("output_config", Map.of("format", Map.of()));
        }
        return params;
    }

    /** The exact answer a request's feasibility and its effective model's capability imply. */
    private static NativeStructuredOutputSupport expectedSupport(
            boolean feasible, boolean capable) {
        if (!feasible) {
            return NativeStructuredOutputSupport.INFEASIBLE;
        }
        return capable
                ? NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                : NativeStructuredOutputSupport.FEASIBLE;
    }

    @Test
    @DisplayName("the query is infeasible exactly when the native branch is skipped")
    void testQueryAgreesWithTheNativeBranch() {
        // Comparing the answer against what the request ends up carrying, rather than against a
        // literal, is what keeps the query and the branch from drifting in step. The schema form,
        // the caller's format, the tools and the request model all vary.
        AnthropicChatModelConnection connection = connection();
        for (Object schema :
                Arrays.asList(Answer.class, Tally.class, Note.class, "row<name STRING>", null)) {
            for (boolean callerConfig : List.of(false, true)) {
                for (List<Tool> tools :
                        Arrays.asList(List.<Tool>of(), List.<Tool>of(new StubTool()), null)) {
                    for (String model : Arrays.asList(CAPABLE_MODEL, INCAPABLE_MODEL)) {
                        Map<String, Object> modelParams =
                                paramsWithCallerOutputConfig(model, callerConfig);
                        NativeStructuredOutputSupport answer =
                                connection.supportsNativeStructuredOutput(
                                        schema, tools, modelParams);

                        MessageCreateParams built =
                                connection.buildRequest(userMessage(), tools, modelParams, schema);

                        NativeStructuredOutputSupport expected =
                                expectedSupport(
                                        schema == Answer.class && !callerConfig,
                                        model.equals(CAPABLE_MODEL));
                        String label =
                                String.format(
                                        "schema %s, callerConfig %s, tools %s," + " model %s",
                                        schema, callerConfig, tools, model);

                        assertThat(answer).as(label).isEqualTo(expected);
                        assertThat(built.outputConfig().flatMap(OutputConfig::format).isPresent())
                                .as(label)
                                .isEqualTo(expected != NativeStructuredOutputSupport.INFEASIBLE);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("a caller-supplied output_config.format makes a POJO schema infeasible")
    void testQueryFollowsTheCallerOutputConfig() {
        // Pinning the answer itself, not just its agreement with the branch: dropping this
        // conjunct from both would leave the two in agreement.
        assertThat(support(connection(), paramsWithCallerOutputConfig(CAPABLE_MODEL, false)))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        assertThat(support(connection(), paramsWithCallerOutputConfig(CAPABLE_MODEL, true)))
                .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
    }

    @Test
    @DisplayName("an unlisted model answers FEASIBLE and its request still carries the schema")
    void testQuerySeparatesCapabilityFromFeasibility() {
        // Folding capability into feasibility would report INFEASIBLE, which a NATIVE policy cannot
        // overrule; folding it into the request would drop a schema that policy chose to send.
        Map<String, Object> incapable = paramsWithModel(INCAPABLE_MODEL);

        assertThat(support(connection(), incapable))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(
                        nativeSchemaProperties(
                                connection()
                                        .buildRequest(
                                                userMessage(), List.of(), incapable, Answer.class)))
                .containsExactly("verdict");
    }

    @Test
    @DisplayName("the query reads its tools and parameters without consuming them")
    void testQueryDoesNotConsumeItsInputs() {
        // The same tools and parameters go on to build the request the answer was about, so a
        // query that took anything out of either would answer about one request and build another.
        // Both are immutable, so a consuming implementation raises rather than silently differing.
        List<Tool> tools = List.of(new StubTool());
        Map<String, Object> modelParams =
                Map.of("model", CAPABLE_MODEL, "output_config", Map.of("format", Map.of()));

        connection().supportsNativeStructuredOutput(Answer.class, tools, modelParams);

        assertThat(tools).hasSize(1);
        assertThat(modelParams).containsKey("output_config");
    }

    /** A tool with a closed input schema suitable for strict mode. */
    private static class StubTool extends Tool {
        StubTool() {
            super(
                    new ToolMetadata(
                            "add",
                            "adds",
                            "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"integer\"},\"b\":{\"type\":\"integer\"}},"
                                    + "\"required\":[\"a\",\"b\"],\"additionalProperties\":false}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return ToolResponse.success(List.of());
        }
    }

    @Test
    void testNativeReasoningReplayPreservesSignedAndRedactedBlocks() {
        ChatMessage message =
                ChatMessage.assistant(
                        List.of(
                                new ReasoningBlock(
                                        "think",
                                        Map.of(
                                                "anthropic",
                                                Map.of("type", "thinking", "signature", "signed"))),
                                new ReasoningBlock(
                                        null,
                                        Map.of(
                                                "anthropic",
                                                Map.of(
                                                        "type",
                                                        "redacted_thinking",
                                                        "data",
                                                        "opaque"))),
                                new org.apache.flink.agenticstreams.api.chat.messages.TextBlock(
                                        "answer")));
        ChatMessage restored = ChatMessage.fromMap(message.toMap());
        List<ContentBlockParam> blocks =
                connection()
                        .buildRequest(List.of(restored), List.of(), params(), null)
                        .messages()
                        .get(0)
                        .content()
                        .asContentBlockParams();
        assertThat(blocks).hasSize(3);
        assertThat(blocks.get(0).asThinking().thinking()).isEqualTo("think");
        assertThat(blocks.get(0).asThinking().signature()).isEqualTo("signed");
        assertThat(blocks.get(1).asRedactedThinking().data()).isEqualTo("opaque");
        assertThat(blocks.get(2).asText().text()).isEqualTo("answer");
    }
}
