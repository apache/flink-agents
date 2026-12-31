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
package org.apache.flink.agenticstreams.integrations.chatmodels.watsonx;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.ReasoningBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Unit tests for {@link WatsonxChatModelConnection}. Request-level tests use a local stub server,
 * so the suite runs in CI without external network access or an API key.
 */
class WatsonxChatModelConnectionTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);
    private static final Function<String, String> NO_ENVIRONMENT = ignored -> null;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CHAT_RESPONSE =
            "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"Hello!\"},\"finish_reason\":\"stop\"}]}";
    private static final String MODEL = "ibm/granite-3-3-8b-instruct";
    private static final Map<String, Object> CALLER_FORMAT = Map.of("type", "json_object");

    /**
     * Output schema fixture shaped to expose the schema-generation settings.
     *
     * <p>{@code counts} is a map whose values carry a type, and {@code getDerived} is a getter
     * backed by no field.
     */
    public static class Report {
        public String summary;
        public Map<String, Integer> counts;
        public Optional<String> note;
        public int total;

        public String getDerived() {
            return summary + total;
        }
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

    public enum Status {
        @JsonProperty("in-progress")
        IN_PROGRESS,
        @JsonProperty("done")
        DONE
    }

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

    private static ResourceDescriptor descriptor(String url, String apiKey, String projectId) {
        ResourceDescriptor.Builder b =
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelConnection.class.getName());
        if (url != null) {
            b.addInitialArgument("url", url);
        }
        if (apiKey != null) {
            b.addInitialArgument("api_key", apiKey);
        }
        if (projectId != null) {
            b.addInitialArgument("project_id", projectId);
        }
        return b.build();
    }

    private static ResourceDescriptor stubDescriptor(
            String baseUrl, boolean useApiKey, int maxRetries) {
        ResourceDescriptor.Builder builder =
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelConnection.class.getName())
                        .addInitialArgument("url", baseUrl)
                        .addInitialArgument("project_id", "test-project")
                        .addInitialArgument("max_retries", maxRetries);
        if (useApiKey) {
            builder.addInitialArgument("api_key", "test-key");
            builder.addInitialArgument("iam_url", baseUrl);
        } else {
            builder.addInitialArgument("token", "test-token");
        }
        return builder.build();
    }

    private static HttpServer startServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(null);
        server.start();
        return server;
    }

    private static String baseUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void sendJson(HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static ChatResult chat(WatsonxChatModelConnection connection) {
        return connection.chat(
                List.of(new ChatMessage(MessageRole.USER, "Hello!")),
                List.of(),
                Map.of("model", MODEL));
    }

    /** A connection that is never sent a request, for the payload-building tests. */
    private static WatsonxChatModelConnection connection() {
        return new WatsonxChatModelConnection(
                descriptor("https://us-south.ml.cloud.ibm.com", "test-key", "test-project"),
                NOOP,
                NO_ENVIRONMENT);
    }

    private static ObjectNode payloadFor(Object outputSchema) {
        return payloadFor(Map.of("model", MODEL), outputSchema);
    }

    private static ObjectNode payloadFor(Map<String, Object> modelParams, Object outputSchema) {
        return connection()
                .buildPayload(
                        List.of(new ChatMessage(MessageRole.USER, "Hello!")),
                        List.of(),
                        modelParams,
                        outputSchema);
    }

    private static JsonNode derivedSchema(Object outputSchema) {
        return payloadFor(outputSchema).path("response_format").path("json_schema").path("schema");
    }

    private static List<String> fieldNames(JsonNode objectNode) {
        List<String> names = new ArrayList<>();
        objectNode.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("missingRequiredConfiguration")
    void testConstructorRejectsMissingRequiredConfiguration(
            String ignoredCaseName,
            String url,
            String apiKey,
            String projectId,
            String expectedMessage) {
        assertThatThrownBy(
                        () ->
                                new WatsonxChatModelConnection(
                                        descriptor(url, apiKey, projectId), NOOP, NO_ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(expectedMessage);
    }

    private static Stream<Arguments> missingRequiredConfiguration() {
        return Stream.of(
                Arguments.of("missing url", null, "test-key", "test-project", "url"),
                Arguments.of(
                        "missing credentials",
                        "https://us-south.ml.cloud.ibm.com",
                        null,
                        "test-project",
                        "credentials"),
                Arguments.of(
                        "missing project or space",
                        "https://us-south.ml.cloud.ibm.com",
                        "test-key",
                        null,
                        "project or space"));
    }

    @Test
    @DisplayName("Constructor accepts space_id without project_id")
    void testConstructorWithSpaceId() {
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelConnection.class.getName())
                        .addInitialArgument("url", " https://us-south.ml.cloud.ibm.com ")
                        .addInitialArgument("api_key", " test-key ")
                        .addInitialArgument("space_id", " test-space ")
                        .build();

        assertThat(new WatsonxChatModelConnection(descriptor, NOOP, NO_ENVIRONMENT))
                .isInstanceOf(BaseChatModelConnection.class);
    }

    @Test
    @DisplayName("Constructor rejects ambiguous scope and credentials")
    void testConstructorRejectsAmbiguousConfiguration() {
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelConnection.class.getName())
                        .addInitialArgument("url", "https://us-south.ml.cloud.ibm.com")
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("project_id", "test-project")
                        .addInitialArgument("space_id", "test-space")
                        .build();

        assertThatThrownBy(() -> new WatsonxChatModelConnection(descriptor, NOOP, NO_ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot both be provided")
                .hasMessageContaining("exactly one");

        ResourceDescriptor credentials =
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelConnection.class.getName())
                        .addInitialArgument("url", " https://us-south.ml.cloud.ibm.com ")
                        .addInitialArgument("api_key", " test-key ")
                        .addInitialArgument("token", " test-token ")
                        .addInitialArgument("project_id", " test-project ")
                        .build();
        assertThatThrownBy(() -> new WatsonxChatModelConnection(credentials, NOOP, NO_ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("api_key and token")
                .hasMessageContaining("exactly one");
    }

    @Test
    void validatesScopeAndCredentialsAfterResolvingEnvironment() {
        ResourceDescriptor desc = descriptor("https://example.com", "key", "project");
        assertThatThrownBy(
                        () ->
                                new WatsonxChatModelConnection(
                                        desc, NOOP, Map.of("WATSONX_SPACE_ID", "space")::get))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("project_id")
                .hasMessageContaining("space_id");
        assertThatThrownBy(
                        () ->
                                new WatsonxChatModelConnection(
                                        desc, NOOP, Map.of("WATSONX_TOKEN", "token")::get))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("api_key")
                .hasMessageContaining("token");
    }

    @ParameterizedTest
    @ValueSource(strings = {"url", "iam_url"})
    void rejectsEmptyEndpointAfterTrimming(String option) {
        ResourceDescriptor desc = descriptor("https://example.com", "key", "project");
        desc.getInitialArguments().put(option, " / ");
        assertThatThrownBy(() -> new WatsonxChatModelConnection(desc, NOOP, NO_ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(option);
    }

    @Test
    void validationErrorsNeverEchoValuesOrCauses() {
        String secret = "{{SECRET_9wm2k7pd}}";
        ResourceDescriptor base = descriptor("https://example.com", "test-key", "test-project");
        for (Map.Entry<String, Object> invalid :
                List.<Map.Entry<String, Object>>of(
                        Map.entry("request_timeout", secret),
                        Map.entry("max_retries", secret),
                        Map.entry("max_retry", secret),
                        Map.entry("api_version", List.of(secret)))) {
            Map<String, Object> args = new HashMap<>(base.getInitialArguments());
            args.put(invalid.getKey(), invalid.getValue());
            Throwable error =
                    catchThrowable(
                            () ->
                                    new WatsonxChatModelConnection(
                                            new ResourceDescriptor(
                                                    WatsonxChatModelConnection.class.getName(),
                                                    args),
                                            NOOP,
                                            NO_ENVIRONMENT));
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

    @Test
    void rejectsUnknownConnectionOptions() {
        ResourceDescriptor desc = descriptor("https://example.com", "key", "project");
        desc.getInitialArguments().put("max_retry", 0);
        assertThatThrownBy(() -> new WatsonxChatModelConnection(desc, NOOP, NO_ENVIRONMENT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_retry");
    }

    @Test
    @DisplayName("Request timeout accepts durations and rejects invalid values")
    void testRequestTimeoutValidation() throws Exception {
        for (Object value : List.of(Duration.ofNanos(1500000), "1500 us", "PT0.0015S", 1500)) {
            ResourceDescriptor descriptor =
                    ResourceDescriptor.Builder.newBuilder(
                                    WatsonxChatModelConnection.class.getName())
                            .addInitialArgument("url", "https://example.com")
                            .addInitialArgument("token", "test-token")
                            .addInitialArgument("project_id", "project")
                            .addInitialArgument("request_timeout", value)
                            .build();
            descriptor =
                    MAPPER.readValue(
                            MAPPER.writeValueAsString(descriptor), ResourceDescriptor.class);
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(descriptor, NOOP, NO_ENVIRONMENT);
            assertThat(connection)
                    .extracting("httpClient")
                    .satisfies(
                            client ->
                                    assertThat(((HttpClient) client).connectTimeout())
                                            .contains(
                                                    value instanceof Number
                                                            ? Duration.ofMillis(1500)
                                                            : Duration.ofNanos(1500000)));
            assertThat(connection)
                    .extracting("requestTimeout")
                    .isEqualTo(
                            value instanceof Number
                                    ? Duration.ofMillis(1500)
                                    : Duration.ofNanos(1500000));
        }
        ResourceDescriptor fractionalTimeout =
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelConnection.class.getName())
                        .addInitialArgument("url", "https://us-south.ml.cloud.ibm.com")
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("project_id", "test-project")
                        .addInitialArgument("request_timeout", "500 ms")
                        .build();
        assertThat(new WatsonxChatModelConnection(fractionalTimeout, NOOP, NO_ENVIRONMENT))
                .isInstanceOf(BaseChatModelConnection.class);

        for (Object invalidTimeout : List.of(0, -1, "1 ns", "invalid", Double.NaN)) {
            ResourceDescriptor invalid =
                    ResourceDescriptor.Builder.newBuilder(
                                    WatsonxChatModelConnection.class.getName())
                            .addInitialArgument("url", "https://us-south.ml.cloud.ibm.com")
                            .addInitialArgument("api_key", "test-key")
                            .addInitialArgument("project_id", "test-project")
                            .addInitialArgument("request_timeout", invalidTimeout)
                            .build();
            assertThatThrownBy(() -> new WatsonxChatModelConnection(invalid, NOOP, NO_ENVIRONMENT))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("request_timeout");
        }
    }

    @Test
    @DisplayName("max_retries must be a non-negative integer")
    void testMaxRetriesValidation() {
        for (Number invalidMaxRetries :
                new Number[] {-1, 0.9, 2147483648L, Double.NaN, Double.POSITIVE_INFINITY}) {
            ResourceDescriptor invalid =
                    ResourceDescriptor.Builder.newBuilder(
                                    WatsonxChatModelConnection.class.getName())
                            .addInitialArgument("url", "https://us-south.ml.cloud.ibm.com")
                            .addInitialArgument("api_key", "test-key")
                            .addInitialArgument("project_id", "test-project")
                            .addInitialArgument("max_retries", invalidMaxRetries)
                            .build();
            assertThatThrownBy(() -> new WatsonxChatModelConnection(invalid, NOOP, NO_ENVIRONMENT))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max_retries");
        }
    }

    @Test
    @DisplayName("System, user, assistant and tool messages convert to the watsonx format")
    void testConvertMessages() {
        ChatMessage assistant =
                ChatMessage.assistant(
                        List.of(new ToolCallBlock("call_abc123", "add", Map.of("a", 1, "b", 2))));
        ChatMessage toolResult =
                ChatMessage.tool(
                        new ToolResultBlock("call_abc123", List.of(new TextBlock("3")), false));

        ArrayNode converted =
                WatsonxChatModelConnection.convertMessages(
                        List.of(
                                new ChatMessage(MessageRole.SYSTEM, "You are helpful."),
                                new ChatMessage(MessageRole.USER, "What is 1 + 2?"),
                                assistant,
                                toolResult));

        assertThat(converted).hasSize(4);
        assertThat(converted.get(0).get("role").asText()).isEqualTo("system");
        assertThat(converted.get(0).get("content").asText()).isEqualTo("You are helpful.");
        assertThat(converted.get(1).get("role").asText()).isEqualTo("user");

        JsonNode assistantNode = converted.get(2);
        assertThat(assistantNode.get("role").asText()).isEqualTo("assistant");
        assertThat(assistantNode.has("content")).isFalse();
        JsonNode toolCall = assistantNode.get("tool_calls").get(0);
        assertThat(toolCall.get("id").asText()).isEqualTo("call_abc123");
        assertThat(toolCall.get("function").get("name").asText()).isEqualTo("add");
        // arguments must be serialized as a JSON string
        assertThat(toolCall.get("function").get("arguments").isTextual()).isTrue();

        JsonNode toolNode = converted.get(3);
        assertThat(toolNode.get("role").asText()).isEqualTo("tool");
        assertThat(toolNode.get("tool_call_id").asText()).isEqualTo("call_abc123");
        assertThat(toolNode.get("content").asText()).isEqualTo("3");
    }

    @Test
    @DisplayName("Tool message without externalId is rejected")
    void testConvertToolMessageWithoutExternalId() {
        assertThatThrownBy(
                        () ->
                                WatsonxChatModelConnection.convertMessages(
                                        List.of(new ChatMessage(MessageRole.TOOL, "3"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ToolResultBlock");
    }

    @Test
    @DisplayName("Model params are copied top-level into the payload")
    void testBuildPayload() {
        ObjectNode payload =
                payloadFor(
                        Map.of(
                                "model",
                                MODEL,
                                "temperature",
                                0.5,
                                "max_completion_tokens",
                                256,
                                "top_p",
                                0.5,
                                "extract_reasoning",
                                true),
                        null);

        assertThat(payload.get("model_id").asText()).isEqualTo(MODEL);
        assertThat(payload.get("temperature").asDouble()).isEqualTo(0.5);
        assertThat(payload.get("max_completion_tokens").asInt()).isEqualTo(256);
        assertThat(payload.get("top_p").asDouble()).isEqualTo(0.5);
        assertThat(payload.get("messages")).hasSize(1);
        // framework control params must not leak into the request
        assertThat(payload.has("model")).isFalse();
        assertThat(payload.has("extract_reasoning")).isFalse();
        assertThat(payload.has("tools")).isFalse();

        for (String key : List.of("model_id", "project_id", "space_id")) {
            assertThatThrownBy(() -> payloadFor(Map.of("model", MODEL, key, "override"), null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @Test
    @DisplayName("Chat response with content and usage parses into a ChatMessage")
    void testParseResponse() throws Exception {
        JsonNode response =
                MAPPER.readTree(
                        "{\"choices\": [{\"index\": 0, \"message\": {\"role\": \"assistant\","
                                + " \"content\": \"Hello there!\"}, \"finish_reason\": \"stop\"}],"
                                + " \"usage\": {\"prompt_tokens\": 100, \"completion_tokens\": 50,"
                                + " \"total_tokens\": 150}}");

        ChatResult message =
                WatsonxChatModelConnection.parseResponse(response, "ibm/granite-3-3-8b-instruct");

        assertThat(message.getMessage().getRole()).isEqualTo(MessageRole.ASSISTANT);
        assertThat(message.getText()).isEqualTo("Hello there!");
        assertThat(message.getModel()).isEqualTo("ibm/granite-3-3-8b-instruct");
        assertThat(message.getUsage().getPromptTokens()).isEqualTo(100L);
        assertThat(message.getUsage().getCompletionTokens()).isEqualTo(50L);
        assertThat(message.getFinishReason()).isEqualTo("stop");
    }

    @Test
    @DisplayName("A finish reason outside the documented set is stored as received")
    void testParseResponseCarriesUnknownFinishReasonVerbatim() throws Exception {
        JsonNode response =
                MAPPER.readTree(
                        "{\"choices\": [{\"index\": 0, \"message\": {\"role\": \"assistant\","
                                + " \"content\": \"hi\"}, \"finish_reason\":"
                                + " \"some_vendor_reason\"}]}");

        ChatResult message = WatsonxChatModelConnection.parseResponse(response, null);

        assertThat(message.getFinishReason()).isEqualTo("some_vendor_reason");
    }

    @Test
    @DisplayName("A response with no finish_reason member yields no key and no error")
    void testParseResponseNoFinishReasonKeyWhenMemberAbsent() throws Exception {
        JsonNode response =
                MAPPER.readTree(
                        "{\"choices\": [{\"index\": 0, \"message\": {\"role\": \"assistant\","
                                + " \"content\": \"hi\"}}]}");

        ChatResult message = WatsonxChatModelConnection.parseResponse(response, null);

        assertThat(message.getFinishReason()).isNull();
    }

    @Test
    @DisplayName("A response whose finish_reason is JSON null yields no key and no error")
    void testParseResponseNoFinishReasonKeyWhenJsonNull() throws Exception {
        JsonNode response =
                MAPPER.readTree(
                        "{\"choices\": [{\"index\": 0, \"message\": {\"role\": \"assistant\","
                                + " \"content\": \"hi\"}, \"finish_reason\": null}]}");

        ChatResult message = WatsonxChatModelConnection.parseResponse(response, null);

        assertThat(message.getFinishReason()).isNull();
    }

    @Test
    @DisplayName("The finish reason is captured independently of the token metrics")
    void testParseResponseCarriesFinishReasonWithoutUsage() throws Exception {
        // modelName is null here, so the usage-metadata branch cannot run; this proves
        // finish_reason capture does not depend on it.
        JsonNode response =
                MAPPER.readTree(
                        "{\"choices\": [{\"index\": 0, \"message\": {\"role\": \"assistant\","
                                + " \"content\": \"hi\"}, \"finish_reason\": \"tool_calls\"}]}");

        ChatResult message = WatsonxChatModelConnection.parseResponse(response, null);

        assertThat(message.getFinishReason()).isEqualTo("tool_calls");
        assertThat(message.getUsage()).isNull();
    }

    @Test
    void testIamRequestUsesConfiguredTimeout() throws Exception {
        HttpServer server = startServer();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger iamRequests = new AtomicInteger();
        server.createContext(
                "/identity/token",
                exchange -> {
                    iamRequests.incrementAndGet();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelConnection.class.getName())
                        .addInitialArgument("url", baseUrl(server))
                        .addInitialArgument("iam_url", baseUrl(server))
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("project_id", "test-project")
                        .addInitialArgument("request_timeout", Duration.ofMillis(500))
                        .addInitialArgument("max_retries", 0)
                        .build();
        try {
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(descriptor, NOOP, NO_ENVIRONMENT);
            assertTimeoutPreemptively(
                    Duration.ofSeconds(5),
                    () ->
                            assertThatThrownBy(() -> chat(connection))
                                    .hasRootCauseInstanceOf(HttpTimeoutException.class));
            assertThat(iamRequests).hasValue(1);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("IAM token is cached and reused between chat requests")
    void testIamTokenIsCached() throws Exception {
        HttpServer server = startServer();
        AtomicInteger iamRequests = new AtomicInteger();
        AtomicInteger chatRequests = new AtomicInteger();
        server.createContext(
                "/identity/token",
                exchange -> {
                    iamRequests.incrementAndGet();
                    sendJson(exchange, 200, "{\"access_token\":\"token-1\",\"expires_in\":3600}");
                });
        server.createContext(
                "/ml/v1/text/chat",
                exchange -> {
                    chatRequests.incrementAndGet();
                    sendJson(exchange, 200, CHAT_RESPONSE);
                });

        try {
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), true, 0), NOOP, NO_ENVIRONMENT);
            assertThat(chat(connection).getText()).isEqualTo("Hello!");
            assertThat(chat(connection).getText()).isEqualTo("Hello!");
            assertThat(iamRequests).hasValue(1);
            assertThat(chatRequests).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("IAM token is refreshed inside the 60-second expiry margin")
    void testIamTokenRefreshMargin() throws Exception {
        HttpServer server = startServer();
        AtomicInteger iamRequests = new AtomicInteger();
        server.createContext(
                "/identity/token",
                exchange -> {
                    int tokenNumber = iamRequests.incrementAndGet();
                    sendJson(
                            exchange,
                            200,
                            "{\"access_token\":\"token-" + tokenNumber + "\",\"expires_in\":60}");
                });
        server.createContext(
                "/ml/v1/text/chat", exchange -> sendJson(exchange, 200, CHAT_RESPONSE));

        try {
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), true, 0), NOOP, NO_ENVIRONMENT);
            chat(connection);
            chat(connection);
            assertThat(iamRequests).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    @DisplayName("Rejected IAM token is refreshed and retried once")
    void testRejectedIamTokenIsRefreshed(int rejectedStatus) throws Exception {
        HttpServer server = startServer();
        AtomicInteger iamRequests = new AtomicInteger();
        AtomicInteger chatRequests = new AtomicInteger();
        server.createContext(
                "/identity/token",
                exchange -> {
                    int tokenNumber = iamRequests.incrementAndGet();
                    sendJson(
                            exchange,
                            200,
                            "{\"access_token\":\"token-" + tokenNumber + "\",\"expires_in\":3600}");
                });
        server.createContext(
                "/ml/v1/text/chat",
                exchange -> {
                    int requestNumber = chatRequests.incrementAndGet();
                    sendJson(
                            exchange,
                            requestNumber == 1 ? rejectedStatus : 200,
                            requestNumber == 1 ? "{}" : CHAT_RESPONSE);
                });

        try {
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), true, 0), NOOP, NO_ENVIRONMENT);
            assertThat(chat(connection).getText()).isEqualTo("Hello!");
            assertThat(iamRequests).hasValue(2);
            assertThat(chatRequests).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void overridesApplyToOneRequestAndInvalidValuesNeverReachHttp() throws Exception {
        HttpServer server = startServer();
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        server.createContext(
                "/ml/v1/text/chat",
                exchange -> {
                    requests.add(MAPPER.readTree(exchange.getRequestBody()));
                    sendJson(exchange, 200, CHAT_RESPONSE);
                });
        try {
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(
                            ResourceDescriptor.Builder.newBuilder(
                                            WatsonxChatModelConnection.class.getName())
                                    .addInitialArgument("project_id", "explicit")
                                    .build(),
                            NOOP,
                            Map.of(
                                            "WATSONX_URL",
                                            baseUrl(server),
                                            "WATSONX_TOKEN",
                                            "token",
                                            "WATSONX_PROJECT_ID",
                                            "environment")
                                    ::get);
            Map<String, Object> extras =
                    Map.ofEntries(
                            entry("max_completion_tokens", "0"),
                            entry("top_p", 0.8),
                            entry("seed", 7),
                            entry("metadata", Map.of("setup", 1)));
            WatsonxChatModelSetup setup =
                    new WatsonxChatModelSetup(
                            ResourceDescriptor.Builder.newBuilder(
                                            WatsonxChatModelSetup.class.getName())
                                    .addInitialArgument("connection", "conn")
                                    .addInitialArgument("max_completion_tokens", -1)
                                    .addInitialArgument("additional_kwargs", extras)
                                    .build(),
                            TestResourceContexts.fromGetResource((name, type) -> connection));
            setup.open();
            List<ChatMessage> messages = List.of(new ChatMessage(MessageRole.USER, "Hello!"));
            Map<String, Object> overrides = new HashMap<>();
            overrides.put("model", MODEL);
            overrides.put("max_completion_tokens", "25");
            overrides.put("temperature", "0");
            overrides.put("metadata", Map.of("call", 2));
            setup.chat(ChatRequest.builder().messages(messages).modelParams(overrides).build());
            overrides.remove("model");
            overrides.put("max_tokens", 10);
            overrides.put("temperature", null);
            overrides.put("max_completion_tokens", null);
            setup.chat(
                    ChatRequest.builder()
                            .messages(messages)
                            .promptArgs(null)
                            .tools(List.of())
                            .modelParams(overrides)
                            .build());
            setup.chat(
                    ChatRequest.builder()
                            .messages(messages)
                            .promptArgs(null)
                            .tools(List.of())
                            .build());

            JsonNode first = requests.get(0);
            assertThat(first.path("project_id").asText()).isEqualTo("explicit");
            assertThat(first.path("model_id").textValue()).isEqualTo(MODEL);
            assertThat(first.path("max_completion_tokens").isInt()).isTrue();
            assertThat(first.path("max_completion_tokens").intValue()).isEqualTo(25);
            assertThat(first.path("temperature").isNumber()).isTrue();
            assertThat(first.path("temperature").doubleValue()).isZero();
            assertThat(first.path("seed").intValue()).isEqualTo(7);
            assertThat(first.path("metadata")).isEqualTo(MAPPER.valueToTree(Map.of("call", 2)));

            JsonNode cleared = requests.get(1);
            assertThat(cleared.has("max_completion_tokens")).isFalse();
            assertThat(cleared.path("max_tokens").intValue()).isEqualTo(10);
            assertThat(cleared.has("temperature")).isFalse();

            JsonNode restored = requests.get(2);
            assertThat(restored.path("max_completion_tokens").isInt()).isTrue();
            assertThat(restored.path("max_completion_tokens").intValue()).isZero();
            assertThat(restored.path("top_p").doubleValue()).isEqualTo(0.8);
            assertThat(restored.has("temperature")).isFalse();
            assertThat(restored.has("max_tokens")).isFalse();
            assertThat(restored.has("additional_kwargs")).isFalse();
            assertThat(restored.path("metadata")).isEqualTo(MAPPER.valueToTree(Map.of("setup", 1)));

            for (Map.Entry<String, ?> invalid :
                    List.of(
                            entry("temperature", 2.1),
                            entry("max_completion_tokens", 2147483648L),
                            entry("messages", List.of(Map.of("role", "user", "content", "other"))),
                            entry("tools", List.of(Map.of("type", "function"))),
                            entry("output_schema", Map.of("type", "object")),
                            entry("model", " "),
                            entry("additional_kwargs", Map.of()))) {
                Map<String, Object> params = Map.of(invalid.getKey(), invalid.getValue());
                assertThatThrownBy(
                                () ->
                                        setup.chat(
                                                ChatRequest.builder()
                                                        .messages(messages)
                                                        .promptArgs(null)
                                                        .tools(List.of())
                                                        .modelParams(params)
                                                        .build()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(invalid.getKey());
            }
            for (String option : List.of("model", "extract_reasoning")) {
                overrides.clear();
                overrides.put(option, null);
                assertThatThrownBy(
                                () ->
                                        setup.chat(
                                                ChatRequest.builder()
                                                        .messages(messages)
                                                        .promptArgs(null)
                                                        .tools(List.of())
                                                        .modelParams(overrides)
                                                        .build()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(option);
            }
            assertThat(requests).hasSize(3);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Retryable response is retried while a client error is not")
    void testRetryLoop() throws Exception {
        HttpServer server = startServer();
        AtomicInteger chatRequests = new AtomicInteger();
        server.createContext(
                "/ml/v1/text/chat",
                exchange -> {
                    int requestNumber = chatRequests.incrementAndGet();
                    sendJson(
                            exchange,
                            requestNumber == 1 ? 503 : 200,
                            requestNumber == 1 ? "{}" : CHAT_RESPONSE);
                });

        try {
            WatsonxChatModelConnection noRetries =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), false, 0), NOOP, NO_ENVIRONMENT);
            assertThatThrownBy(() -> chat(noRetries)).hasMessageContaining("status 503");
            assertThat(chatRequests).hasValue(1);
            chatRequests.set(0);

            WatsonxChatModelConnection retryingConnection =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), false, 1), NOOP, NO_ENVIRONMENT);
            assertThat(chat(retryingConnection).getText()).isEqualTo("Hello!");
            assertThat(chatRequests).hasValue(2);

            server.removeContext("/ml/v1/text/chat");
            chatRequests.set(0);
            server.createContext(
                    "/ml/v1/text/chat",
                    exchange -> {
                        chatRequests.incrementAndGet();
                        sendJson(exchange, 400, "{\"error\":\"bad request\"}");
                    });
            WatsonxChatModelConnection nonRetryingConnection =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), false, 3), NOOP, NO_ENVIRONMENT);
            assertThatThrownBy(() -> chat(nonRetryingConnection))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("status 400");
            assertThat(chatRequests).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Reasoning blocks are extracted without changing plain content")
    void testExtractReasoning() {
        assertThat(WatsonxChatModelConnection.extractReasoning("<think>Plan</think>\nAnswer"))
                .containsExactly("Answer", "Plan");
        String plainContent = "| 1  | 2  |\n\n    indented";
        assertThat(WatsonxChatModelConnection.extractReasoning(plainContent))
                .containsExactly(plainContent, null);
        assertThat(WatsonxChatModelConnection.extractReasoning("<think> </think>Answer"))
                .containsExactly("Answer", null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Answer", ""})
    @DisplayName("An empty reasoning section leaves no tags and no ReasoningBlock")
    void testChatRemovesEmptyReasoningSection(String answer) throws Exception {
        assertEmptyReasoningSectionRemoved("<think></think>", answer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u3000", "\u00a0", " \u2003\u0085"})
    @DisplayName("A reasoning section of Unicode whitespace keeps the reply's indentation")
    void testChatRemovesUnicodeWhitespaceReasoningSection(String whitespace) throws Exception {
        assertEmptyReasoningSectionRemoved("<think>" + whitespace + "</think>", "    code");
    }

    private void assertEmptyReasoningSectionRemoved(String section, String answer)
            throws Exception {
        HttpServer server = startServer();
        server.createContext(
                "/ml/v1/text/chat",
                exchange ->
                        sendJson(
                                exchange,
                                200,
                                "{\"choices\": [{\"message\": {\"role\": \"assistant\","
                                        + " \"content\": \""
                                        + section
                                        + answer
                                        + "\"}, \"finish_reason\": \"stop\"}]}"));
        try {
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), false, 0), NOOP, NO_ENVIRONMENT);
            ChatResult result =
                    connection.chat(
                            List.of(ChatMessage.user("hello")),
                            List.of(),
                            Map.of("model", MODEL, "extract_reasoning", true));
            assertThat(result.getText()).isEqualTo(answer);
            assertThat(result.getMessage().getBlocks())
                    .noneMatch(block -> block instanceof ReasoningBlock);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Transient HTTP statuses are retryable and backoff honors Retry-After")
    void testRetryPolicy() {
        assertThat(WatsonxChatModelConnection.isRetryableStatus(408)).isTrue();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(429)).isTrue();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(500)).isTrue();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(502)).isTrue();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(503)).isTrue();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(504)).isTrue();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(200)).isFalse();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(400)).isFalse();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(401)).isFalse();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(501)).isFalse();
        assertThat(WatsonxChatModelConnection.isRetryableStatus(505)).isFalse();

        // exponential backoff, capped
        assertThat(WatsonxChatModelConnection.retryDelayMillis(0, null)).isEqualTo(1000L);
        assertThat(WatsonxChatModelConnection.retryDelayMillis(1, null)).isEqualTo(2000L);
        assertThat(WatsonxChatModelConnection.retryDelayMillis(10, null)).isEqualTo(10_000L);
        // Retry-After wins when larger, is capped, and non-numeric values are ignored
        assertThat(WatsonxChatModelConnection.retryDelayMillis(0, "5")).isEqualTo(5000L);
        assertThat(WatsonxChatModelConnection.retryDelayMillis(0, "600")).isEqualTo(30_000L);
        assertThat(WatsonxChatModelConnection.retryDelayMillis(0, "not-a-number")).isEqualTo(1000L);
    }

    @Test
    @DisplayName("Tool arguments in messy model-emitted formats are parsed into a map")
    void testParseToolArguments() throws Exception {
        // clean JSON object string
        assertThat(
                        WatsonxChatModelConnection.parseToolArguments(
                                MAPPER.readTree("\"{\\\"a\\\": 1, \\\"b\\\": 2}\"")))
                .isEqualTo(Map.of("a", 1, "b", 2));
        // double-encoded JSON string
        assertThat(
                        WatsonxChatModelConnection.parseToolArguments(
                                MAPPER.readTree("\"\\\"{\\\\\\\"a\\\\\\\": 1}\\\"\"")))
                .isEqualTo(Map.of("a", 1));
        // single-quoted pseudo-JSON
        assertThat(
                        WatsonxChatModelConnection.parseToolArguments(
                                MAPPER.readTree("\"{'a': 17, 'b': 25}\"")))
                .isEqualTo(Map.of("a", 17, "b", 25));
        // already an object node
        assertThat(WatsonxChatModelConnection.parseToolArguments(MAPPER.readTree("{\"a\": 1}")))
                .isEqualTo(Map.of("a", 1));
        // missing or empty -> empty map
        assertThat(WatsonxChatModelConnection.parseToolArguments(null)).isEmpty();
        assertThat(WatsonxChatModelConnection.parseToolArguments(MAPPER.readTree("\"\"")))
                .isEmpty();
        // Flink 1.20 restores the map by adding entries
        WatsonxChatModelConnection.parseToolArguments(null).put("a", 1);
        WatsonxChatModelConnection.parseToolArguments(MAPPER.readTree("\"\"")).put("a", 1);
        // garbage -> descriptive error carrying the raw value
        assertThatThrownBy(
                        () ->
                                WatsonxChatModelConnection.parseToolArguments(
                                        MAPPER.readTree("\"not json at all\"")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("not json at all");
    }

    @Test
    @DisplayName("Chat response with tool calls parses arguments and preserves the original id")
    void testParseResponseWithToolCalls() throws Exception {
        JsonNode response =
                MAPPER.readTree(
                        "{\"choices\": [{\"index\": 0, \"message\": {\"role\": \"assistant\","
                                + " \"tool_calls\": [{\"id\": \"call_abc123\", \"type\":"
                                + " \"function\", \"function\": {\"name\": \"add\", \"arguments\":"
                                + " \"{\\\"a\\\": 1, \\\"b\\\": 2}\"}}]}, \"finish_reason\":"
                                + " \"tool_calls\"}]}");

        ChatResult message = WatsonxChatModelConnection.parseResponse(response, null);

        assertThat(message.getToolCalls()).hasSize(1);
        ToolCallBlock toolCall = message.getToolCalls().get(0);
        assertThat(toolCall.getCallId()).isEqualTo("call_abc123");
        assertThat(toolCall.getName()).isEqualTo("add");
        assertThat(toolCall.getInput()).isEqualTo(Map.of("a", 1, "b", 2));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(
            strings = {
                "ibm/granite-3-3-8b-instruct",
                "meta-llama/llama-3-3-70b-instruct",
                "mistralai/mistral-large",
                " "
            })
    @DisplayName("Native is recommended for any model, since the endpoint provides it")
    void queryRecommendsNativeForAnyModel(String model) {
        // Capability comes from the serving runtime the chat API requires rather than from the
        // model, so a model allowlist here would silently drop back to the prompt fallback for
        // anything the list had not caught up with. Null and blank are included because the
        // answer does not depend on the model at all.
        Map<String, Object> modelParams = new HashMap<>();
        modelParams.put("model", model);
        assertThat(connection().supportsNativeStructuredOutput(Report.class, null, modelParams))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @Test
    @DisplayName("A POJO output schema is sent as a native json_schema response format")
    void buildPayloadWritesResponseFormatForPojoSchema() {
        ObjectNode payload = payloadFor(Report.class);

        JsonNode responseFormat = payload.path("response_format");
        assertThat(responseFormat.path("type").asText()).isEqualTo("json_schema");
        JsonNode jsonSchema = responseFormat.path("json_schema");
        assertThat(jsonSchema.path("name").asText()).isEqualTo("Report");
        assertThat(jsonSchema.path("strict").booleanValue()).isTrue();
        assertThat(fieldNames(jsonSchema.path("schema").path("properties")))
                .containsExactlyInAnyOrder("summary", "counts", "note", "total");
    }

    @Test
    @DisplayName("No output schema leaves the payload without a response format")
    void buildPayloadOmitsResponseFormatWithoutSchema() {
        ObjectNode payload = payloadFor(null);

        // A null is still a present response_format field in the serialized body, so the key has
        // to be absent rather than written as null.
        assertThat(payload.has("response_format")).isFalse();
    }

    @Test
    @DisplayName("A RowTypeInfo-shaped schema stays on the prompt fallback")
    void buildPayloadOmitsResponseFormatForRowTypeInfo() {
        // A RowTypeInfo schema arrives wrapped rather than as a bare POJO Class, so it must not
        // activate native structured output. The wrapper cannot be built here because RowTypeInfo
        // is not on this module's classpath; any non-Class schema object exercises the same gate.
        // Deriving a schema from it must degrade to the fallback instead of failing the request.
        Object nonClassSchema = "row<name STRING>";

        ObjectNode payload = payloadFor(nonClassSchema);

        assertThat(payload.has("response_format")).isFalse();
    }

    /** Minimal tool carrying only metadata; never invoked in these tests. */
    private static final class SchemaOnlyTool extends Tool {
        SchemaOnlyTool() {
            super(new ToolMetadata("add", "Add two numbers.", "{\"type\":\"object\"}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            throw new UnsupportedOperationException("not invoked in this test");
        }
    }

    @Test
    @DisplayName("The query is infeasible exactly when the native branch is skipped")
    void queryAgreesWithTheNativeBranch() {
        // Comparing the answer against what the payload ends up carrying, rather than against a
        // literal, is what keeps the query and the branch from drifting in step. Capability does
        // not depend on the model here, so the schema form is the only thing that moves.
        WatsonxChatModelConnection connection = connection();

        for (Object schema : Arrays.asList(Report.class, "row<name STRING>", null)) {
            for (List<Tool> tools :
                    Arrays.asList(List.<Tool>of(), List.<Tool>of(new SchemaOnlyTool()), null)) {
                NativeStructuredOutputSupport answer =
                        connection.supportsNativeStructuredOutput(
                                schema, tools, Map.of("model", MODEL));

                ObjectNode payload =
                        connection.buildPayload(
                                List.of(new ChatMessage(MessageRole.USER, "Hello!")),
                                tools,
                                Map.of("model", MODEL),
                                schema);

                assertThat(answer)
                        .as("schema %s, tools %s", schema, tools)
                        .isEqualTo(
                                payload.has("response_format")
                                        ? NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                                        : NativeStructuredOutputSupport.INFEASIBLE);
            }
        }
    }

    @Test
    @DisplayName("Bound tools do not make a POJO schema infeasible here")
    void queryIgnoresBoundTools() {
        // watsonx's native branch imposes no empty-tools precondition, unlike Gemini's. Pinning the
        // answer keeps the query from acquiring one by being copied from a connection that does.
        assertThat(
                        connection()
                                .supportsNativeStructuredOutput(
                                        Report.class,
                                        List.of(new SchemaOnlyTool()),
                                        Map.of("model", MODEL)))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @Test
    @DisplayName("A caller response format does not make a POJO schema infeasible")
    void queryIgnoresACallerResponseFormat() {
        // The conflict between a caller response_format and a derived schema is raised by the
        // branch rather than being reported as infeasible, so the query has to keep answering
        // feasible here. Reporting INFEASIBLE instead would silently turn that error into a
        // skipped branch.
        assertThat(
                        connection()
                                .supportsNativeStructuredOutput(
                                        Report.class, List.of(), callerFormatInModelParams()))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        assertThat(
                        connection()
                                .supportsNativeStructuredOutput(
                                        Report.class, List.of(), callerFormatInAdditionalKwargs()))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @Test
    @DisplayName("The query reads its tools and parameters without consuming them")
    void queryDoesNotConsumeItsInputs() {
        // The same tools and parameters go on to build the payload the answer was about, so a
        // query that took anything out of either would answer about one request and build another.
        // Both are immutable, so a consuming implementation raises rather than silently differing.
        List<Tool> tools = List.of(new SchemaOnlyTool());
        Map<String, Object> modelParams = Map.of("model", MODEL);

        connection().supportsNativeStructuredOutput(Report.class, tools, modelParams);

        assertThat(tools).hasSize(1);
        assertThat(modelParams).isEqualTo(Map.of("model", MODEL));
    }

    @Test
    @DisplayName("The derived schema lists enum constants the way Jackson deserializes them")
    void derivedSchemaFollowsJacksonEnumValues() throws Exception {
        JsonNode properties = derivedSchema(Ticket.class).path("properties");

        // Every listed value is one the model may emit, so each has to deserialize into the enum.
        // Listed by constant name instead, the caller's mapper refuses every value the schema
        // allows.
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
    @DisplayName("The derived schema gives map values their own schema")
    void derivedSchemaGivesMapValuesTheirSchema() {
        JsonNode counts = derivedSchema(Report.class).path("properties").path("counts");

        // A map without a value schema admits any value, so a response can satisfy the schema and
        // still fail to deserialize into the declared value type at the caller.
        assertThat(counts.path("additionalProperties").isObject()).isTrue();
        assertThat(counts.path("additionalProperties").path("type").asText()).isEqualTo("integer");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callerSuppliedResponseFormats")
    @DisplayName("A caller response format alongside an output schema is rejected")
    void chatWithSchemaAndCallerResponseFormatRaises(
            String ignoredCaseName, Map<String, Object> modelParams) throws Exception {
        HttpServer server = startServer();
        server.createContext(
                "/ml/v1/text/chat", exchange -> sendJson(exchange, 200, CHAT_RESPONSE));

        try {
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), false, 0), NOOP, NO_ENVIRONMENT);

            // Both channels land in the same payload field as the derived schema, so letting
            // either side win silently sends a format the caller never asked for, or drops the
            // schema the agent depends on to parse the reply. The stub answers the request, so a
            // guard that stops rejecting the combination fails here rather than hanging on a call
            // to the real endpoint.
            assertThatThrownBy(
                            () ->
                                    connection.chat(
                                            List.of(new ChatMessage(MessageRole.USER, "Hello!")),
                                            List.of(),
                                            modelParams,
                                            Report.class))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("response_format");
        } finally {
            server.stop(0);
        }
    }

    private static Stream<Arguments> callerSuppliedResponseFormats() {
        return Stream.of(
                Arguments.of("model params", callerFormatInModelParams()),
                Arguments.of("additional_kwargs", callerFormatInAdditionalKwargs()));
    }

    private static Map<String, Object> callerFormatInModelParams() {
        return Map.of("model", MODEL, "response_format", CALLER_FORMAT);
    }

    private static Map<String, Object> callerFormatInAdditionalKwargs() {
        return new WatsonxChatModelSetup(
                        ResourceDescriptor.Builder.newBuilder(WatsonxChatModelSetup.class.getName())
                                .addInitialArgument("connection", "conn")
                                .addInitialArgument("model", MODEL)
                                .addInitialArgument(
                                        "additional_kwargs",
                                        Map.of("response_format", CALLER_FORMAT))
                                .build(),
                        NOOP)
                .getParameters();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("skippedNativePathsWithCallerResponseFormat")
    @DisplayName("A caller response format is forwarded when no schema is translated")
    void callerResponseFormatSurvivesWhenNoSchemaIsSent(
            String ignoredCaseName, Map<String, Object> modelParams, Object outputSchema) {
        // response_format is on none of the reserved sets, so callers set it directly today. The
        // rejection belongs to the branch that actually derives a schema: applied any wider it
        // turns every one of those existing calls into an error.
        ObjectNode payload = payloadFor(modelParams, outputSchema);

        assertThat(payload.path("response_format")).isEqualTo(MAPPER.valueToTree(CALLER_FORMAT));
    }

    private static Stream<Arguments> skippedNativePathsWithCallerResponseFormat() {
        return Stream.of(
                Arguments.of("no schema, model params", callerFormatInModelParams(), null),
                Arguments.of(
                        "no schema, additional_kwargs", callerFormatInAdditionalKwargs(), null),
                // A schema the branch cannot translate skips it for the other reason, so the
                // caller's value has to survive that arm too.
                Arguments.of(
                        "untranslatable schema, model params",
                        callerFormatInModelParams(),
                        "row<name STRING>"));
    }

    @Test
    @DisplayName("The serialized request body carries response_format at the document root")
    void serializedRequestBodyCarriesResponseFormatAtRoot() throws Exception {
        HttpServer server = startServer();
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        server.createContext(
                "/ml/v1/text/chat",
                exchange -> {
                    captured.set(MAPPER.readTree(exchange.getRequestBody()));
                    sendJson(exchange, 200, CHAT_RESPONSE);
                });

        try {
            WatsonxChatModelConnection connection =
                    new WatsonxChatModelConnection(
                            stubDescriptor(baseUrl(server), false, 0), NOOP, NO_ENVIRONMENT);

            connection.chat(
                    List.of(new ChatMessage(MessageRole.USER, "Hello!")),
                    List.of(),
                    Map.of("model", MODEL),
                    Report.class);

            // The scope id is injected after the payload is built, so only the wire body proves
            // that a schema handed to chat reaches the request at all, and that it sits at the
            // root beside the other request fields rather than nested inside one of them.
            JsonNode body = captured.get();
            assertThat(body).isNotNull();
            assertThat(body.has("response_format")).isTrue();
            assertThat(body.path("response_format").path("json_schema").path("name").asText())
                    .isEqualTo("Report");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Media blocks fail explicitly instead of being dropped")
    void testMediaBlocksFailExplicitly() {
        List<ChatMessage> messages =
                List.of(
                        ChatMessage.user(
                                List.of(
                                        TextBlock.of("Describe this"),
                                        ImageBlock.fromBase64("image/png", "aGVsbG8="))));

        String expected =
                "IBM watsonx.ai cannot send an image block (image/png, base64 source): this"
                        + " integration sends text only.";
        assertThatThrownBy(() -> connection().chat(messages, List.of(), new HashMap<>(), null))
                .isInstanceOf(UnsupportedContentBlockException.class)
                .hasMessage(expected);
        // The three-argument overload is what BaseChatModelSetup calls.
        assertThatThrownBy(() -> connection().chat(messages, List.of(), new HashMap<>()))
                .isInstanceOf(UnsupportedContentBlockException.class)
                .hasMessage(expected);
    }
}
