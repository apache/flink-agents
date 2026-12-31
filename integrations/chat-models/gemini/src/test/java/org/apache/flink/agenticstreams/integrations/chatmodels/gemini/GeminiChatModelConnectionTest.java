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

package org.apache.flink.agenticstreams.integrations.chatmodels.gemini;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.Part;
import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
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
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

/**
 * Unit tests for {@link GeminiChatModelConnection}. These exercise the protocol-conversion logic
 * with no network access beyond a loopback stub, so they run in CI without any API key.
 */
class GeminiChatModelConnectionTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    /** A model Google documents native structured-output support for. */
    private static final String CAPABLE_MODEL = "gemini-2.5-flash";

    /** A model on the same endpoint that is outside the Gemini family. */
    private static final String INCAPABLE_MODEL = "gemma-4-31b-it";

    private static ResourceDescriptor descriptor(String apiKey, String baseUrl) {
        ResourceDescriptor.Builder b =
                ResourceDescriptor.Builder.newBuilder(GeminiChatModelConnection.class.getName());
        if (apiKey != null) {
            b.addInitialArgument("api_key", apiKey);
        }
        if (baseUrl != null) {
            b.addInitialArgument("base_url", baseUrl);
        }
        return b.build();
    }

    private static GeminiChatModelConnection connection() {
        return new GeminiChatModelConnection(descriptor("test-key", null), NOOP);
    }

    /**
     * Model parameters for one request; mutable so a test can add keys before handing them over.
     */
    private static Map<String, Object> params() {
        return new HashMap<>();
    }

    private static List<ChatMessage> userMessage() {
        return List.of(ChatMessage.user("hi"));
    }

    private static JsonNode nativeSchema(GenerateContentConfig config) {
        return (JsonNode) config.responseJsonSchema().orElseThrow();
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /**
     * Output schema fixture shaped to expose the derivation settings: fields are declared out of
     * alphabetical order, and {@code counts} is a map whose values carry a type.
     */
    public static class Report {
        public String summary;
        public Map<String, Integer> counts;
        public Optional<String> note;
        public int total;
    }

    /** Output schema fixture with a {@code JsonNode} field, which holds any JSON value. */
    public static class Note {
        public String title;
        public JsonNode body;
    }

    /** Output schema fixture whose map values are {@code JsonNode}s. */
    public static class Catalog {
        public Map<String, JsonNode> entries;
    }

    /** Nested type reused by two described fields of {@link Addresses}. */
    public static class Address {
        public String street;
    }

    /**
     * Output schema fixture whose reused nested type is extracted into {@code $defs}, so each
     * described field emits a {@code $ref} that would otherwise carry a {@code description}
     * sibling.
     */
    public static class Addresses {
        @JsonPropertyDescription("home address")
        public Address home;

        @JsonPropertyDescription("work address")
        public Address work;
    }

    /**
     * Output schema fixture that reuses {@link Addresses}, so the forbidden pairing also appears
     * inside a {@code $defs} entry rather than only among the root's own properties.
     */
    public static class Building {
        @JsonPropertyDescription("primary occupant")
        public Addresses primary;

        @JsonPropertyDescription("secondary occupant")
        public Addresses secondary;
    }

    /**
     * Subtype union whose branches victools renders as a {@code $ref} each, inside an {@code anyOf}
     * array.
     */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Dog.class, name = "dog"),
        @JsonSubTypes.Type(value = Cat.class, name = "cat")
    })
    public abstract static class Animal {
        public String name;
    }

    public static class Dog extends Animal {
        public int barks;
    }

    public static class Cat extends Animal {
        public int lives;
    }

    /**
     * Output schema fixture whose two described fields share a subtype union, so every {@code $ref}
     * carrying a forbidden sibling sits inside an {@code anyOf} array rather than directly under a
     * {@code properties} map.
     */
    public static class Owner {
        @JsonPropertyDescription("the pet")
        public Animal pet;

        @JsonPropertyDescription("the backup pet")
        public Animal backup;
    }

    /**
     * Output schema fixture declaring a property literally named {@code $ref}, which puts a member
     * of that name into the enclosing {@code properties} map without making that map a reference.
     */
    public static class RefNamedProperty {
        @JsonProperty("$ref")
        public String reference;

        public String other;
    }

    /**
     * Output schema fixture whose enums are written under values other than their Java names, one
     * through per-constant {@code @JsonProperty} and one through a {@code @JsonValue} method.
     */
    public static class Ticket {
        public Status status;
        public Severity severity;
    }

    public enum Status {
        @JsonProperty("in-progress")
        IN_PROGRESS,
        @JsonProperty("done")
        DONE
    }

    public enum Severity {
        LOW("low"),
        HIGH("high");

        private final String wire;

        Severity(String wire) {
            this.wire = wire;
        }

        @JsonValue
        public String wire() {
            return wire;
        }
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
    @DisplayName("Constructor with api_key creates a connection")
    void testConstructorWithApiKey() {
        GeminiChatModelConnection conn = connection();
        assertThat(conn).isInstanceOf(BaseChatModelConnection.class);
    }

    @Test
    @DisplayName("Constructor with base_url (proxy) creates a connection without api_key")
    void testConstructorWithBaseUrl() {
        GeminiChatModelConnection conn =
                new GeminiChatModelConnection(descriptor(null, "http://127.0.0.1:15799"), NOOP);
        assertThat(conn).isInstanceOf(BaseChatModelConnection.class);
    }

    @Test
    @DisplayName("Constructor throws when neither api_key nor base_url is provided")
    void testConstructorThrowsWithoutCredentials() {
        assertThatThrownBy(() -> new GeminiChatModelConnection(descriptor(null, null), NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("api_key or base_url");
    }

    @ParameterizedTest
    @ValueSource(strings = {"model", "project", "location", "api_keys"})
    void rejectsConnectionOptionsThatWouldOtherwiseBeIgnored(String key) {
        ResourceDescriptor descriptor =
                new ResourceDescriptor(
                        GeminiChatModelConnection.class.getName(),
                        Map.of("api_key", "test-key", key, "ignored"));
        assertThatThrownBy(() -> new GeminiChatModelConnection(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void rejectsInvalidApiKeysEvenWithACustomEndpoint() {
        for (Object key : List.of(" ", 42)) {
            ResourceDescriptor descriptor =
                    new ResourceDescriptor(
                            GeminiChatModelConnection.class.getName(),
                            Map.of("api_key", key, "base_url", "http://127.0.0.1"));
            assertThatThrownBy(() -> new GeminiChatModelConnection(descriptor, NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("api_key");
        }
    }

    @Test
    void rejectsDeveloperKeyOnVertexWithoutEchoingIt() {
        ResourceDescriptor descriptor =
                new ResourceDescriptor(
                        GeminiChatModelConnection.class.getName(),
                        Map.of(
                                "vertex_ai",
                                true,
                                "api_key",
                                "private-key",
                                "base_url",
                                "http://127.0.0.1"));
        assertThatThrownBy(() -> new GeminiChatModelConnection(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("api_key")
                .hasMessageNotContaining("private-key");
    }

    @Test
    void customVertexEndpointRequiresExplicitProjectAndLocation() {
        for (Map<String, Object> supplied :
                List.<Map<String, Object>>of(
                        Map.of(),
                        Map.of("project", "test-project"),
                        Map.of("location", "us-central1"))) {
            Map<String, Object> arguments = new HashMap<>(supplied);
            arguments.put("vertex_ai", true);
            arguments.put("base_url", "http://127.0.0.1");
            ResourceDescriptor descriptor =
                    new ResourceDescriptor(GeminiChatModelConnection.class.getName(), arguments);
            assertThatThrownBy(() -> new GeminiChatModelConnection(descriptor, NOOP))
                    .as("Vertex options %s", supplied)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("project")
                    .hasMessageContaining("location")
                    .hasMessageContaining("base_url");
        }
    }

    @Test
    void defaultVertexEndpointLeavesProjectAndLocationToTheSdk() {
        GeminiConnectionConfiguration config =
                GeminiConnectionConfiguration.fromArguments(Map.of("vertex_ai", true));
        assertThat(config.get(GeminiConnectionConfiguration.PROJECT)).isNull();
        assertThat(config.get(GeminiConnectionConfiguration.LOCATION)).isNull();
    }

    @Test
    void vertexOptionsReachTheSdkWithoutResolvingCredentials() {
        Client.Builder builder =
                sdkBuilder(
                        Map.of(
                                "vertex_ai", true,
                                "project", "test-project",
                                "location", "us-central1",
                                "base_url", "http://127.0.0.1"));
        verify(builder).vertexAI(true);
        verify(builder).project("test-project");
        verify(builder).location("us-central1");
        HttpOptions options = httpOptions(builder);
        assertThat(options.baseUrl()).hasValue("http://127.0.0.1");
        assertThat(options.retryOptions()).isEmpty();
    }

    @Test
    void zeroRetriesAloneLimitsTheSdkToOneAttempt() {
        Client.Builder builder = sdkBuilder(Map.of("api_key", "test-key", "max_retries", 0));
        assertThat(httpOptions(builder).retryOptions().orElseThrow().attempts()).hasValue(1);
    }

    @Test
    void sdkAttemptsIncludeTheFirstRequestAndPreserveOtherHttpOptions() {
        Client.Builder builder =
                sdkBuilder(
                        Map.of("base_url", "http://127.0.0.1", "timeout", 1500, "max_retries", 2));
        HttpOptions options = httpOptions(builder);
        assertThat(options.baseUrl()).hasValue("http://127.0.0.1");
        assertThat(options.timeout()).hasValue(1500);
        assertThat(options.retryOptions().orElseThrow().attempts()).hasValue(3);
    }

    @Test
    void rejectsInvalidRetryCountsBeforeAddingTheFirstAttempt() {
        for (Object retries : List.of(-1, 1.5, Integer.MAX_VALUE)) {
            assertThatThrownBy(
                            () ->
                                    GeminiConnectionConfiguration.fromArguments(
                                            Map.of("api_key", "test-key", "max_retries", retries)))
                    .as("max_retries %s", retries)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max_retries");
        }
    }

    private static Client.Builder sdkBuilder(Map<String, Object> arguments) {
        Client.Builder builder = mock(Client.Builder.class, RETURNS_SELF);
        try (MockedStatic<Client> client = mockStatic(Client.class)) {
            client.when(Client::builder).thenReturn(builder);
            new GeminiChatModelConnection(
                    new ResourceDescriptor(GeminiChatModelConnection.class.getName(), arguments),
                    NOOP);
            verify(builder).build();
            return builder;
        }
    }

    private static HttpOptions httpOptions(Client.Builder builder) {
        ArgumentCaptor<HttpOptions> options = ArgumentCaptor.forClass(HttpOptions.class);
        verify(builder).httpOptions(options.capture());
        return options.getValue();
    }

    @Test
    @DisplayName("convertToContent maps USER role to a Gemini user turn")
    void testConvertUserMessage() {
        Content content =
                GeminiChatUtils.convertToContent(ChatMessage.user("hello"), Collections.emptyMap());
        assertThat(content.role()).hasValue("user");
        assertThat(content.parts().orElseThrow().get(0).text()).hasValue("hello");
    }

    @Test
    @DisplayName("convertToContent maps ASSISTANT role to a Gemini model turn")
    void testConvertAssistantMessage() {
        Content content =
                GeminiChatUtils.convertToContent(
                        ChatMessage.assistant("hi there"), Collections.emptyMap());
        assertThat(content.role()).hasValue("model");
        assertThat(content.parts().orElseThrow().get(0).text()).hasValue("hi there");
    }

    @Test
    @DisplayName("convertToContent uses explicit `name` in metadata when supplied")
    void testConvertToolMessageWithExplicitName() {
        ChatMessage tool =
                ChatMessage.tool(
                        new ToolResultBlock(
                                "call_abc", List.of(new TextBlock("sunny, 22C")), false));
        tool.getMetadata().put("name", "get_weather");

        Content content = GeminiChatUtils.convertToContent(tool, Collections.emptyMap());
        assertThat(content.role()).hasValue("user");
        Part part = content.parts().orElseThrow().get(0);
        assertThat(part.functionResponse()).isPresent();
        assertThat(part.functionResponse().orElseThrow().name()).hasValue("get_weather");
    }

    @Test
    @DisplayName(
            "convertToContent resolves the function name from `callId` when the runtime omits "
                    + "`name` (matches ChatModelAction's emission shape)")
    void testRuntimeShapeToolMessageResolvesNameFromExternalId() {
        // The tool result refers to the assistant tool call by its call ID.
        ChatMessage tool =
                ChatMessage.tool(
                        new ToolResultBlock(
                                "call_abc", List.of(new TextBlock("sunny, 22C")), false));

        Map<String, ToolCallBlock> calls =
                Map.of("call_abc", new ToolCallBlock("call_abc", "get_weather", Map.of()));

        Content content = GeminiChatUtils.convertToContent(tool, calls);
        assertThat(content.role()).hasValue("user");
        Part part = content.parts().orElseThrow().get(0);
        assertThat(part.functionResponse()).isPresent();
        assertThat(part.functionResponse().orElseThrow().name()).hasValue("get_weather");
    }

    @Test
    @DisplayName(
            "convertToContent throws only when the function name truly cannot be resolved (no "
                    + "`name`, no matching `callId`)")
    void testConvertToolMessageThrowsWhenUnresolvable() {
        ChatMessage tool =
                ChatMessage.tool(
                        new ToolResultBlock(
                                "call_unknown", List.of(new TextBlock("result")), false));

        assertThatThrownBy(() -> GeminiChatUtils.convertToContent(tool, Collections.emptyMap()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tool call name");
    }

    @Test
    @DisplayName("convertFunctionCall captures name, args, id and Base64 thoughtSignature")
    void testConvertFunctionCall() {
        FunctionCall fc =
                FunctionCall.builder()
                        .id("call_1")
                        .name("get_weather")
                        .args(Map.of("city", "Tokyo"))
                        .build();
        byte[] signature = new byte[] {1, 2, 3, 4};

        ToolCallBlock toolCall = GeminiChatUtils.convertFunctionCall(fc, signature);

        assertThat(toolCall.getCallId()).isEqualTo("call_1");
        assertThat(toolCall.getName()).isEqualTo("get_weather");
        assertThat(toolCall.getInput()).isEqualTo(Map.of("city", "Tokyo"));
        assertThat(toolCall.getMetadata().get("thought_signature"))
                .isEqualTo(Base64.getEncoder().encodeToString(signature));
    }

    @Test
    @DisplayName("convertFunctionCall omits thought_signature when absent")
    void testConvertFunctionCallNoSignature() {
        FunctionCall fc = FunctionCall.builder().name("noop").args(Map.of()).build();
        ToolCallBlock toolCall = GeminiChatUtils.convertFunctionCall(fc, null);
        assertThat(toolCall.getMetadata()).doesNotContainKey("thought_signature");
    }

    @Test
    @DisplayName(
            "convertFunctionCall synthesizes a unique id when the API omits functionCall.id, so"
                    + " parallel id-less calls cannot collide")
    void testConvertFunctionCallWithoutIdSynthesizesUniqueIds() {
        // The Gemini Developer API frequently returns functionCall parts with no id.
        FunctionCall first = FunctionCall.builder().name("get_weather").args(Map.of()).build();
        FunctionCall second = FunctionCall.builder().name("get_time").args(Map.of()).build();

        ToolCallBlock firstCall = GeminiChatUtils.convertFunctionCall(first, null);
        ToolCallBlock secondCall = GeminiChatUtils.convertFunctionCall(second, null);

        assertThat(firstCall.getCallId()).isNotNull();
        assertThat(firstCall.getMetadata()).containsEntry("synthetic_id", Boolean.TRUE);
        // ToolCallAction keys success/responses/error on `id`; distinct ids are what prevent two
        // parallel id-less calls from overwriting each other.
        assertThat(firstCall.getCallId()).isNotEqualTo(secondCall.getCallId());
    }

    @Test
    @DisplayName("A synthetic id is never echoed back to the Gemini API on replay")
    void testSyntheticIdNotEchoedToGemini() {
        FunctionCall fc = FunctionCall.builder().name("get_weather").args(Map.of()).build();

        ToolCallBlock toolCall = GeminiChatUtils.convertFunctionCall(fc, null);
        Part part = GeminiChatUtils.convertToolCallToPart(toolCall);

        FunctionCall replayed = part.functionCall().orElseThrow();
        assertThat(replayed.id()).isEmpty();
        assertThat(replayed.name()).hasValue("get_weather");
    }

    @Test
    @DisplayName(
            "Second turn resolves the function name via the synthetic id (full id-less round"
                    + " trip)")
    void testSyntheticIdResolvesFunctionNameOnSecondTurn() {
        FunctionCall fc = FunctionCall.builder().name("get_weather").args(Map.of()).build();

        ToolCallBlock toolCall = GeminiChatUtils.convertFunctionCall(fc, null);
        String syntheticId = toolCall.getCallId();

        // Assistant turn carrying the id-less tool call, exactly as convertResponse builds it.
        ChatMessage assistant = ChatMessage.assistant(List.of(toolCall));

        // The tool result refers to the assistant tool call by its call ID.
        ChatMessage tool =
                ChatMessage.tool(
                        new ToolResultBlock(
                                syntheticId, List.of(new TextBlock("sunny, 22C")), false));

        Content content = GeminiChatUtils.convertToContents(List.of(assistant, tool)).get(1);

        Part part = content.parts().orElseThrow().get(0);
        assertThat(part.functionResponse()).isPresent();
        assertThat(part.functionResponse().orElseThrow().name()).hasValue("get_weather");
    }

    private static ToolCallBlock lookupCall(String callId, String city) {
        return GeminiChatUtils.convertFunctionCall(
                FunctionCall.builder().id(callId).name("lookup").args(Map.of("city", city)).build(),
                null);
    }

    private static ChatMessage lookupResult(String callId, String text) {
        return ChatMessage.tool(new ToolResultBlock(callId, List.of(new TextBlock(text)), false));
    }

    private static FunctionResponse functionResponse(
            ChatMessage message, Map<String, ToolCallBlock> calls) {
        Content content = GeminiChatUtils.convertToContent(message, calls);
        return content.parts().orElseThrow().get(0).functionResponse().orElseThrow();
    }

    @Test
    @DisplayName(
            "Parallel calls to one function send each result back with the id Gemini gave its own"
                    + " call")
    void testToolResultsCarryTheProviderIdOfTheirCall() {
        ToolCallBlock paris = lookupCall("call_b", "Paris");
        ToolCallBlock berlin = lookupCall("call_a", "Berlin");
        ChatMessage assistant = ChatMessage.assistant(List.of(paris, berlin));
        ChatMessage parisResult = lookupResult("call_b", "18C");
        ChatMessage berlinResult = lookupResult("call_a", "11C");

        Map<String, ToolCallBlock> calls = Map.of("call_b", paris, "call_a", berlin);

        assertThat(functionResponse(parisResult, calls).id()).hasValue("call_b");
        assertThat(functionResponse(berlinResult, calls).id()).hasValue("call_a");
        assertThat(functionResponse(parisResult, calls).response().orElseThrow())
                .containsEntry("result", "18C");
    }

    @Test
    @DisplayName(
            "chat sends two parallel calls to one function back in one user turn, each response"
                    + " with the id Gemini gave its own call")
    void testChatSendsParallelCallsToOneFunctionInOneTurnWithTheirIds() throws Exception {
        JsonNode contents =
                outgoingContents(
                        List.of(
                                ChatMessage.user("weather in Paris and Berlin?"),
                                ChatMessage.assistant(
                                        List.of(
                                                lookupCall("call_b", "Paris"),
                                                lookupCall("call_a", "Berlin"))),
                                lookupResult("call_b", "18C"),
                                lookupResult("call_a", "11C")));

        assertThat(contents).hasSize(3);
        JsonNode toolTurn = contents.get(2);
        assertThat(toolTurn.path("role").asText()).isEqualTo("user");
        JsonNode parts = toolTurn.path("parts");
        assertThat(parts).hasSize(2);

        JsonNode paris = parts.get(0).path("functionResponse");
        assertThat(paris.path("name").asText()).isEqualTo("lookup");
        assertThat(paris.path("id").asText()).isEqualTo("call_b");
        assertThat(paris.path("response").path("result").asText()).isEqualTo("18C");

        JsonNode berlin = parts.get(1).path("functionResponse");
        assertThat(berlin.path("name").asText()).isEqualTo("lookup");
        assertThat(berlin.path("id").asText()).isEqualTo("call_a");
        assertThat(berlin.path("response").path("result").asText()).isEqualTo("11C");
    }

    /**
     * The {@code contents} one {@code chat} request carried, captured from a loopback stub, so a
     * test asserts what reaches Gemini rather than what the conversion returns on its own.
     */
    private static JsonNode outgoingContents(List<ChatMessage> messages) throws Exception {
        AtomicReference<JsonNode> contents = new AtomicReference<>();
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    try {
                        contents.set(mapper.readTree(exchange.getRequestBody()).path("contents"));
                        byte[] body =
                                ("{\"candidates\":[{\"content\":{\"role\":\"model\","
                                                + "\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}")
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        try {
            GeminiChatModelConnection connection =
                    new GeminiChatModelConnection(
                            descriptor(
                                    "test-key",
                                    "http://127.0.0.1:" + server.getAddress().getPort()),
                            NOOP);
            try {
                connection.chat(messages, List.of(), Map.of("model", CAPABLE_MODEL));
            } finally {
                connection.close();
            }
        } finally {
            server.stop(0);
        }
        return contents.get();
    }

    /** A tool call carrying the ID Gemini gave it, as {@code convertResponse} builds it. */
    private static ToolCallBlock providerCall(String callId, String name) {
        return GeminiChatUtils.convertFunctionCall(
                FunctionCall.builder().id(callId).name(name).args(Map.of()).build(), null);
    }

    /** The function response of part {@code part} of a converted turn. */
    private static FunctionResponse functionResponse(Content content, int part) {
        return content.parts().orElseThrow().get(part).functionResponse().orElseThrow();
    }

    @Test
    @DisplayName(
            "chat sends each result of two turns reusing one call ID under its own call's name"
                    + " and id")
    void testChatSendsEachResultUnderItsOwnTurnsCall() throws Exception {
        JsonNode contents =
                outgoingContents(
                        List.of(
                                ChatMessage.user("weather and time in Tokyo?"),
                                ChatMessage.assistant(List.of(providerCall("1", "weather"))),
                                lookupResult("1", "sunny"),
                                ChatMessage.assistant(List.of(providerCall("1", "time"))),
                                lookupResult("1", "10:00")));

        assertThat(contents).hasSize(5);
        JsonNode first = contents.get(2).path("parts").get(0).path("functionResponse");
        assertThat(first.path("name").asText()).isEqualTo("weather");
        assertThat(first.path("id").asText()).isEqualTo("1");
        assertThat(first.path("response").path("result").asText()).isEqualTo("sunny");

        JsonNode second = contents.get(4).path("parts").get(0).path("functionResponse");
        assertThat(second.path("name").asText()).isEqualTo("time");
        assertThat(second.path("id").asText()).isEqualTo("1");
        assertThat(second.path("response").path("result").asText()).isEqualTo("10:00");
    }

    @Test
    @DisplayName(
            "Results that follow two call turns each resolve against their own call, not only"
                    + " the latest turn's")
    void testResultsFollowingTwoCallTurnsResolve() {
        List<Content> contents =
                GeminiChatUtils.convertToContents(
                        List.of(
                                ChatMessage.assistant(List.of(providerCall("a", "weather"))),
                                ChatMessage.assistant(List.of(providerCall("b", "time"))),
                                lookupResult("a", "sunny"),
                                lookupResult("b", "10:00")));

        assertThat(contents).hasSize(3);
        assertThat(functionResponse(contents.get(2), 0).name()).hasValue("weather");
        assertThat(functionResponse(contents.get(2), 0).id()).hasValue("a");
        assertThat(functionResponse(contents.get(2), 1).name()).hasValue("time");
        assertThat(functionResponse(contents.get(2), 1).id()).hasValue("b");
    }

    @Test
    @DisplayName("A text-only assistant turn between a call and its result does not hide the call")
    void testTextOnlyTurnBetweenACallAndItsResult() {
        List<Content> contents =
                GeminiChatUtils.convertToContents(
                        List.of(
                                ChatMessage.assistant(List.of(providerCall("a", "weather"))),
                                ChatMessage.assistant("checking that now"),
                                lookupResult("a", "sunny")));

        assertThat(functionResponse(contents.get(2), 0).name()).hasValue("weather");
        assertThat(functionResponse(contents.get(2), 0).id()).hasValue("a");
    }

    @Test
    @DisplayName(
            "A result with an explicit `name` and no preceding call is sent without an id, even"
                    + " when a later turn uses its call ID")
    void testResultWithoutAPrecedingCallOmitsALaterTurnsId() {
        ChatMessage orphan = lookupResult("1", "sunny");
        orphan.getMetadata().put("name", "weather");
        ChatMessage reuse = ChatMessage.assistant(List.of(providerCall("1", "time")));

        List<Content> contents = GeminiChatUtils.convertToContents(List.of(orphan, reuse));

        FunctionResponse response = functionResponse(contents.get(0), 0);
        assertThat(response.name()).hasValue("weather");
        assertThat(response.id()).isEmpty();
    }

    @Test
    @DisplayName("A result without `name` metadata whose call appears only after it raises")
    void testResultBeforeItsOnlyCallRaises() {
        ChatMessage early = lookupResult("1", "sunny");
        ChatMessage call = ChatMessage.assistant(List.of(providerCall("1", "weather")));

        assertThatThrownBy(() -> GeminiChatUtils.convertToContents(List.of(early, call)))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Tool result has no matching tool call name: 1");
    }

    @Test
    @DisplayName("A synthetic id stays internal: the tool result is sent without an id")
    void testSyntheticIdNotEchoedOnToolResult() {
        FunctionCall fc = FunctionCall.builder().name("lookup").args(Map.of()).build();
        ToolCallBlock toolCall = GeminiChatUtils.convertFunctionCall(fc, null);
        ChatMessage result = lookupResult(toolCall.getCallId(), "18C");

        Map<String, ToolCallBlock> calls = Map.of(toolCall.getCallId(), toolCall);

        FunctionResponse response = functionResponse(result, calls);
        assertThat(response.id()).isEmpty();
        assertThat(response.name()).hasValue("lookup");
    }

    @Test
    @DisplayName("A tool result whose call is not in the history is sent without an id")
    void testToolResultWithoutMatchingCallOmitsId() {
        ChatMessage result = lookupResult("call_b", "18C");
        result.getMetadata().put("name", "lookup");

        FunctionResponse response = functionResponse(result, Collections.emptyMap());
        assertThat(response.id()).isEmpty();
        assertThat(response.name()).hasValue("lookup");
    }

    @Test
    @DisplayName("Tool-call round-trip preserves name, args and thoughtSignature")
    void testToolCallRoundTrip() {
        byte[] signature = new byte[] {9, 8, 7};
        FunctionCall fc =
                FunctionCall.builder()
                        .id("c1")
                        .name("get_weather")
                        .args(Map.of("city", "Osaka"))
                        .build();

        ToolCallBlock toolCall = GeminiChatUtils.convertFunctionCall(fc, signature);
        Part part = GeminiChatUtils.convertToolCallToPart(toolCall);

        assertThat(part.functionCall()).isPresent();
        FunctionCall rebuilt = part.functionCall().orElseThrow();
        assertThat(rebuilt.name()).hasValue("get_weather");
        assertThat(rebuilt.args().orElseThrow()).containsEntry("city", "Osaka");
        assertThat(part.thoughtSignature()).isPresent();
        assertThat(part.thoughtSignature().orElseThrow()).isEqualTo(signature);
    }

    @Test
    @DisplayName("convertToContent embeds tool calls into the assistant model turn")
    void testAssistantWithToolCalls() {
        FunctionCall fc =
                FunctionCall.builder()
                        .id("c2")
                        .name("get_weather")
                        .args(Map.of("city", "Kyoto"))
                        .build();
        ToolCallBlock toolCall = GeminiChatUtils.convertFunctionCall(fc, null);
        ChatMessage assistant = ChatMessage.assistant(List.of(toolCall));

        Content content = GeminiChatUtils.convertToContent(assistant, Collections.emptyMap());
        assertThat(content.role()).hasValue("model");
        assertThat(content.parts().orElseThrow())
                .anySatisfy(p -> assertThat(p.functionCall()).isPresent());
    }

    @Test
    @DisplayName(
            "convertToContents mirrors what ChatModelAction emits: ASSISTANT turn carries "
                    + "tool-call block, follow-up TOOL turn carries only callId")
    void testRuntimeShapeMultiTurn() {
        // Step 1: simulate the assistant's tool-call turn produced by convertFunctionCall.
        FunctionCall fc =
                FunctionCall.builder()
                        .id("call_xyz")
                        .name("get_weather")
                        .args(Map.of("city", "Tokyo"))
                        .build();
        ToolCallBlock toolCall = GeminiChatUtils.convertFunctionCall(fc, null);
        ChatMessage assistantTurn = ChatMessage.assistant(List.of(toolCall));

        // Step 2: the runtime emits a TOOL message with only callId (no name).
        ChatMessage toolTurn =
                ChatMessage.tool(
                        new ToolResultBlock(
                                "call_xyz", List.of(new TextBlock("sunny, 22C")), false));

        List<ChatMessage> conversation =
                List.of(ChatMessage.user("weather in Tokyo?"), assistantTurn, toolTurn);

        // Round-trip: TOOL message converts to a functionResponse with the recovered name.
        Content content = GeminiChatUtils.convertToContents(conversation).get(2);
        assertThat(content.parts().orElseThrow().get(0).functionResponse().orElseThrow().name())
                .hasValue("get_weather");
    }

    @Test
    @DisplayName(
            "chat() merges parallel tool results across an intervening SYSTEM message and keeps"
                    + " distinct tool rounds separate")
    void testChatSendsParallelToolResultsInSingleUserContentTurn() throws Exception {
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    try {
                        requestBody.set(mapper.readTree(exchange.getRequestBody()));
                        byte[] body =
                                ("{\"candidates\":[{\"content\":{\"role\":\"model\","
                                                + "\"parts\":[{\"text\":\"Tokyo is 71.6F at 15:00.\"}]},"
                                                + "\"finishReason\":\"STOP\"}]}")
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            GeminiChatModelConnection connection =
                    new GeminiChatModelConnection(descriptor("test-key", baseUrl), NOOP);
            try {
                List<ChatMessage> conversation =
                        List.of(
                                ChatMessage.system("You are a helpful assistant."),
                                ChatMessage.user(
                                        "Check weather and time in Tokyo, then convert to F."),
                                ChatMessage.assistant(
                                        List.of(
                                                new ToolCallBlock(
                                                        "call_1",
                                                        "get_weather",
                                                        Map.of("city", "Tokyo")),
                                                new ToolCallBlock(
                                                        "call_2",
                                                        "get_time",
                                                        Map.of("city", "Tokyo")))),
                                ChatMessage.tool(
                                        new ToolResultBlock(
                                                "call_1", List.of(new TextBlock("22C")), false)),
                                ChatMessage.system("extra guidance"),
                                ChatMessage.tool(
                                        new ToolResultBlock(
                                                "call_2", List.of(new TextBlock("15:00")), false)),
                                ChatMessage.assistant(
                                        List.of(
                                                new ToolCallBlock(
                                                        "call_3",
                                                        "to_fahrenheit",
                                                        Map.of("celsius", 22)))),
                                ChatMessage.tool(
                                        new ToolResultBlock(
                                                "call_3", List.of(new TextBlock("71.6F")), false)));

                connection.chat(conversation, List.of(), Map.of("model", CAPABLE_MODEL));

                JsonNode contents = requestBody.get().path("contents");
                assertThat(contents.isArray()).isTrue();
                assertThat(contents).hasSize(5);
                assertThat(contents.get(0).path("role").asText()).isEqualTo("user");
                assertThat(contents.get(1).path("role").asText()).isEqualTo("model");
                assertThat(contents.get(1).path("parts")).hasSize(2);

                JsonNode round1ToolTurn = contents.get(2);
                assertThat(round1ToolTurn.path("role").asText()).isEqualTo("user");
                JsonNode round1Parts = round1ToolTurn.path("parts");
                assertThat(round1Parts).hasSize(2);
                assertThat(round1Parts.get(0).path("functionResponse").path("name").asText())
                        .isEqualTo("get_weather");
                assertThat(
                                round1Parts
                                        .get(0)
                                        .path("functionResponse")
                                        .path("response")
                                        .path("result")
                                        .asText())
                        .isEqualTo("22C");
                assertThat(round1Parts.get(1).path("functionResponse").path("name").asText())
                        .isEqualTo("get_time");
                assertThat(
                                round1Parts
                                        .get(1)
                                        .path("functionResponse")
                                        .path("response")
                                        .path("result")
                                        .asText())
                        .isEqualTo("15:00");

                assertThat(contents.get(3).path("role").asText()).isEqualTo("model");
                assertThat(contents.get(3).path("parts")).hasSize(1);

                JsonNode round2ToolTurn = contents.get(4);
                assertThat(round2ToolTurn.path("role").asText()).isEqualTo("user");
                JsonNode round2Parts = round2ToolTurn.path("parts");
                assertThat(round2Parts).hasSize(1);
                assertThat(round2Parts.get(0).path("functionResponse").path("name").asText())
                        .isEqualTo("to_fahrenheit");
                assertThat(
                                round2Parts
                                        .get(0)
                                        .path("functionResponse")
                                        .path("response")
                                        .path("result")
                                        .asText())
                        .isEqualTo("71.6F");
            } finally {
                connection.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName(
            "applyAdditionalKwargs forwards top_k, top_p and stop_sequences onto the "
                    + "GenerateContentConfig")
    void testApplyAdditionalKwargs() {
        GenerateContentConfig.Builder builder = GenerateContentConfig.builder();
        Map<String, Object> kwargs =
                Map.of("top_k", 40, "top_p", 0.9, "stop_sequences", List.of("END", "STOP"));

        connection().applyAdditionalKwargs(builder, kwargs);

        GenerateContentConfig config = builder.build();
        assertThat(config.topK()).hasValue(40f);
        assertThat(config.topP()).hasValue(0.9f);
        assertThat(config.stopSequences().orElseThrow()).containsExactly("END", "STOP");
    }

    @Test
    @DisplayName("applyAdditionalKwargs ignores unknown keys without throwing (logs a warning)")
    void testApplyAdditionalKwargsIgnoresUnknown() {
        GenerateContentConfig.Builder builder = GenerateContentConfig.builder();
        connection().applyAdditionalKwargs(builder, Map.of("not_a_real_param", "x"));
        GenerateContentConfig config = builder.build();
        assertThat(config).isNotNull();
        // Unknown key must not leak into a known field.
        assertThat(config.topK()).isEmpty();
        assertThat(config.topP()).isEmpty();
    }

    @Test
    @DisplayName(
            "applyAdditionalKwargs ignores known keys with the wrong value type without throwing "
                    + "(e.g. top_k as a String) — must not silently set a wrong value either")
    void testApplyAdditionalKwargsIgnoresTypeMismatch() {
        GenerateContentConfig.Builder builder = GenerateContentConfig.builder();
        connection()
                .applyAdditionalKwargs(
                        builder,
                        Map.of(
                                "top_k", "fast", // wrong type
                                "stop_sequences", "STOP" // wrong type (should be List)
                                ));
        GenerateContentConfig config = builder.build();
        assertThat(config.topK()).isEmpty();
        assertThat(config.stopSequences()).isEmpty();
    }

    @Test
    @DisplayName("buildConfig lifts SYSTEM messages into the config's systemInstruction")
    void buildConfigAppliesSystemInstruction() {
        List<ChatMessage> messages =
                List.of(ChatMessage.system("be terse"), ChatMessage.user("hi"));

        GenerateContentConfig config = connection().buildConfig(messages, null, params(), null);

        Content instruction = config.systemInstruction().orElseThrow();
        // Exactly one part: the USER turn must not be lifted into the system instruction.
        List<Part> parts = instruction.parts().orElseThrow();
        assertThat(parts).hasSize(1);
        assertThat(parts.get(0).text()).hasValue("be terse");
    }

    @Test
    @DisplayName("buildConfig applies flat sampling options")
    void buildConfigForwardsAdditionalKwargs() {
        Map<String, Object> arguments = params();
        arguments.putAll(Map.of("top_k", 40, "top_p", 0.9));

        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, arguments, null);

        assertThat(config.topK()).hasValue(40f);
        assertThat(config.topP()).hasValue(0.9f);
    }

    @Test
    @DisplayName("buildConfig sets temperature and max_output_tokens from the arguments map")
    void buildConfigSetsTemperatureAndMaxOutputTokens() {
        Map<String, Object> arguments = params();
        arguments.put("temperature", 0.25);
        arguments.put("max_output_tokens", 512);

        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, arguments, null);

        assertThat(config.temperature()).hasValue(0.25f);
        assertThat(config.maxOutputTokens()).hasValue(512);
    }

    @Test
    void rejectsFractionalTokenLimit() {
        Map<String, Object> arguments = params();
        arguments.put("max_output_tokens", 2.5);
        assertThatThrownBy(() -> connection().buildConfig(userMessage(), null, arguments, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_output_tokens");
    }

    @Test
    @DisplayName("buildConfig wires declared tools into the config")
    void buildConfigSetsToolsWhenPresent() {
        GenerateContentConfig config =
                connection()
                        .buildConfig(userMessage(), List.of(new SchemaOnlyTool()), params(), null);

        List<FunctionDeclaration> declarations =
                config.tools().orElseThrow().get(0).functionDeclarations().orElseThrow();
        assertThat(declarations).hasSize(1);
        assertThat(declarations.get(0).name()).hasValue("add");
        assertThat(declarations.get(0).description()).hasValue("Add two numbers.");
        assertThat(declarations.get(0).parametersJsonSchema()).hasValue(Map.of("type", "object"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "gemini-3.1-pro-preview",
                "gemini-3.8-flash",
                "gemini-3.5-flash-lite",
                "gemini-2.5-pro",
                "gemini-2.5-flash",
                "gemini-robotics-er-1.6-preview"
            })
    @DisplayName("Every live Gemini text model is recommended native")
    void queryRecommendsNativeForTextModels(String model) {
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "gemini-3.1-flash-image",
                "gemini-2.5-flash-image",
                "gemini-2.5-flash-preview-tts",
                "gemini-2.5-flash-native-audio-preview-12-2025",
                "gemini-3.1-flash-live-preview",
                "gemini-3.5-transcribe",
                "gemini-embedding-001",
                "gemini-omni-flash"
            })
    @DisplayName(
            "A non-text output modality is not recommended though it carries the family prefix")
    void queryReportsNonTextModalitiesFeasibleOnly(String model) {
        // gemini-2.5-flash-image is the case the marker exists for: its published capability row
        // claims support, and the service answers 400 "JSON mode is not enabled for this model".
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "gemini-"})
    @DisplayName("A null, blank or bare-prefix model is feasible but not recommended")
    void queryReportsNullBlankAndBarePrefixFeasibleOnly(String model) {
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "models/gemini-2.5-flash",
                "gemma-4-31b-it",
                "tunedModels/my-tune",
                "gemini",
                "imagen-4.0-generate-001"
            })
    @DisplayName("A name outside the family is feasible but not recommended")
    void queryReportsOutsideFamilyFeasibleOnly(String model) {
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    /** The query's answer for a POJO, no tools, and the request model. */
    private static NativeStructuredOutputSupport supportFor(String model) {
        // Without a default, a null or blank model reaches the capability check unresolved.
        return connection()
                .supportsNativeStructuredOutput(Report.class, List.of(), paramsWithModel(model));
    }

    @Test
    @DisplayName("A POJO schema is sent as responseJsonSchema alongside a JSON response mime type")
    void nativeSchemaAppliedForPojo() {
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), Report.class);

        assertThat(config.responseMimeType()).hasValue("application/json");
        JsonNode schema = nativeSchema(config);
        assertThat(schema.path("type").asText()).isEqualTo("object");
        assertThat(fieldNames(schema.path("properties")))
                .containsExactly("summary", "counts", "note", "total");
    }

    @Test
    @DisplayName("A RowTypeInfo-shaped schema is skipped rather than rejected")
    void nativeSchemaSkippedForRowTypeInfo() {
        // A RowTypeInfo schema arrives wrapped in OutputSchema rather than as a bare POJO Class,
        // so it must not activate native structured output. OutputSchema cannot be instantiated
        // here because RowTypeInfo is not on this module's classpath; any non-Class schema object
        // exercises the same gate.
        Object nonClassSchema = "row<name STRING>";

        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), nonClassSchema);

        assertThat(config.responseJsonSchema()).isEmpty();
        assertThat(config.responseMimeType()).isEmpty();
    }

    @Test
    @DisplayName("A request carrying tools keeps the tools and drops the schema")
    void nativeSchemaSkippedWhenToolsPresent() {
        // Outside a documented preview, Gemini answers a request combining function declarations
        // with a JSON response mime type with 400 INVALID_ARGUMENT, so the schema degrades to the
        // prompt fallback rather than failing the whole request.
        GenerateContentConfig config =
                connection()
                        .buildConfig(
                                userMessage(),
                                List.of(new SchemaOnlyTool()),
                                params(),
                                Report.class);

        assertThat(config.tools()).isPresent();
        assertThat(config.responseJsonSchema()).isEmpty();
        assertThat(config.responseMimeType()).isEmpty();
    }

    @Test
    @DisplayName("No output schema leaves the response format unconstrained")
    void nullSchemaLeavesRequestUnconstrained() {
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), null);

        assertThat(config.responseJsonSchema()).isEmpty();
        assertThat(config.responseMimeType()).isEmpty();
    }

    @Test
    @DisplayName("A schema reaching a JsonNode is skipped, directly or as a map's values")
    void nativeSchemaSkippedForJsonNode() {
        // The generator describes a JsonNode as an object and the native schema closes it, so it
        // would admit only {} and the model would return that. A map with typed values keeps its
        // value schema and stays native, as the Report fixture shows.
        for (Class<?> schema : List.of(Note.class, Catalog.class)) {
            GenerateContentConfig config =
                    connection().buildConfig(userMessage(), null, params(), schema);

            assertThat(config.responseJsonSchema()).as(schema.getSimpleName()).isEmpty();
            assertThat(config.responseMimeType()).as(schema.getSimpleName()).isEmpty();
            assertThat(connection().supportsNativeStructuredOutput(schema, List.of(), params()))
                    .as(schema.getSimpleName())
                    .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
        }
    }

    @Test
    @DisplayName("The derived schema lists enum constants by the values Jackson deserializes")
    void derivedSchemaListsEnumsByTheirJacksonWireValues() throws Exception {
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), Ticket.class);
        JsonNode properties = nativeSchema(config).path("properties");
        JsonNode statusValues = properties.path("status").path("enum");
        JsonNode severityValues = properties.path("severity").path("enum");

        assertThat(statusValues.toString()).isEqualTo("[\"in-progress\",\"done\"]");
        assertThat(severityValues.toString()).isEqualTo("[\"low\",\"high\"]");
        // A response built from the permitted values must read back with the plain ObjectMapper
        // the structured-output read-back uses.
        String response =
                "{\"status\":"
                        + statusValues.get(0)
                        + ",\"severity\":"
                        + severityValues.get(1)
                        + "}";
        Ticket ticket = new ObjectMapper().readValue(response, Ticket.class);
        assertThat(ticket.status).isEqualTo(Status.IN_PROGRESS);
        assertThat(ticket.severity).isEqualTo(Severity.HIGH);
    }

    @Test
    @DisplayName("The derived schema closes objects without unsetting a map's value schema")
    void derivedSchemaClosesObjects() {
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), Report.class);
        JsonNode schema = nativeSchema(config);

        // No Gemini document states that a schema without the keyword is closed, so an undeclared
        // key the ObjectMapper then rejects is admissible unless the schema says otherwise.
        assertThat(schema.path("additionalProperties").isBoolean()).isTrue();
        assertThat(schema.path("additionalProperties").asBoolean()).isFalse();
        // The closure applies to the enclosing object, never to a map's declared value type.
        assertThat(
                        schema.path("properties")
                                .path("counts")
                                .path("additionalProperties")
                                .path("type")
                                .asText())
                .isEqualTo("integer");
    }

    @Test
    @DisplayName("A $ref carries no sibling that Gemini forbids beside it")
    void derivedSchemaStripsRefSiblings() {
        // Gemini states that a sub-schema setting $ref may set no other property except those
        // starting with $. A described field whose type is reused is extracted into $defs and
        // emits exactly that pairing.
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), Addresses.class);
        JsonNode properties = nativeSchema(config).path("properties");

        assertThat(properties.path("home").path("$ref").isTextual()).isTrue();
        assertThat(fieldNames(properties.path("home"))).containsExactly("$ref");
        assertThat(fieldNames(properties.path("work"))).containsExactly("$ref");
    }

    @Test
    @DisplayName("A $ref nested inside a $defs entry is stripped too")
    void derivedSchemaStripsRefSiblingsInsideDefs() {
        // Reusing a type that itself reuses one puts the forbidden pairing four levels down, under
        // $defs rather than under the root's properties, so a walk that only visited the root's
        // own properties would leave it in place.
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), Building.class);
        JsonNode nested = nativeSchema(config).path("$defs").path("Addresses").path("properties");

        assertThat(nested.path("home").path("$ref").isTextual()).isTrue();
        assertThat(fieldNames(nested.path("home"))).containsExactly("$ref");
        assertThat(fieldNames(nested.path("work"))).containsExactly("$ref");
    }

    @Test
    @DisplayName("A $ref inside an anyOf array is stripped, so the walk descends through arrays")
    void derivedSchemaStripsRefSiblingsInsideAnyOfBranches() {
        // A subtype union renders as an anyOf array of $refs, and a description on the declaring
        // field is copied onto every branch. These are the only forbidden pairings the generator
        // places inside a JSON array rather than inside an object, so a walk that visited object
        // members only would leave all four in place.
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), Owner.class);
        JsonNode properties = nativeSchema(config).path("properties");

        for (String field : List.of("pet", "backup")) {
            JsonNode branches = properties.path(field).path("anyOf");
            assertThat(branches).hasSize(2);
            branches.forEach(
                    branch -> {
                        assertThat(branch.path("$ref").isTextual()).isTrue();
                        assertThat(fieldNames(branch)).containsExactly("$ref");
                    });
        }
    }

    @Test
    @DisplayName("A property named $ref does not make its enclosing map look like a reference")
    void derivedSchemaKeepsSiblingsOfAPropertyNamedRef() {
        // The properties map of this class carries a member named $ref whose value is that
        // property's own schema, an object. Treating the map as a reference would delete every
        // other property from it while required still listed them, leaving a document that
        // additionalProperties:false makes unsatisfiable.
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), null, params(), RefNamedProperty.class);
        JsonNode schema = nativeSchema(config);

        assertThat(fieldNames(schema.path("properties"))).containsExactly("$ref", "other");
        List<String> required = new ArrayList<>();
        schema.path("required").forEach(entry -> required.add(entry.asText()));
        assertThat(required).containsExactlyInAnyOrder("$ref", "other");
    }

    @Test
    @DisplayName("The schema-less chat overload delegates to the schema-carrying one")
    void chatWithoutSchemaDelegatesToTheSchemaCarryingOverload() {
        // The three-argument overload holds no body of its own; everything, including the model
        // resolution that raises this error, lives in the four-argument one. A three-argument call
        // that stopped delegating would never reach it.
        GeminiChatModelConnection conn = connection();

        assertThatThrownBy(() -> conn.chat(List.of(ChatMessage.user("hi")), null, params()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
    }

    @Test
    @DisplayName("The query evaluates the request model")
    void queryEvaluatesRequestModel() {
        for (Map<String, Object> modelParams :
                List.<Map<String, Object>>of(params(), paramsWithModel("   "))) {
            assertThat(
                            connection()
                                    .supportsNativeStructuredOutput(
                                            Report.class, List.of(), modelParams))
                    .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        }
    }

    private static Map<String, Object> paramsWithModel(String model) {
        Map<String, Object> modelParams = params();
        modelParams.put("model", model);
        return modelParams;
    }

    @Test
    @DisplayName(
            "The query judges the model the request is issued against, which carries the schema")
    void queryJudgesTheModelTheRequestPathResolves() throws Exception {
        AtomicReference<String> requestedPath = new AtomicReference<>();
        AtomicReference<JsonNode> generationConfig = new AtomicReference<>();
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    try {
                        requestedPath.set(exchange.getRequestURI().getPath());
                        generationConfig.set(
                                mapper.readTree(exchange.getRequestBody())
                                        .path("generationConfig"));
                        byte[] body =
                                ("{\"candidates\":[{\"content\":{\"role\":\"model\","
                                                + "\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}")
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            GeminiChatModelConnection connection =
                    new GeminiChatModelConnection(descriptor("test-key", baseUrl), NOOP);
            try {
                GeminiChatModelSetup setup =
                        new GeminiChatModelSetup(
                                new ResourceDescriptor(
                                        GeminiChatModelSetup.class.getName(),
                                        Map.of(
                                                "connection",
                                                "conn",
                                                "model",
                                                CAPABLE_MODEL,
                                                "skills_sources",
                                                List.of())),
                                TestResourceContexts.fromGetResource((name, type) -> connection));
                setup.open();
                Map<String, Object> overrides =
                        Map.of("model", INCAPABLE_MODEL, "temperature", 0, "max_output_tokens", 32);

                assertThat(
                                connection.supportsNativeStructuredOutput(
                                        Report.class, List.of(), overrides))
                        .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
                assertThat(
                                setup.chat(
                                                ChatRequest.builder()
                                                        .messages(userMessage())
                                                        .promptArgs(null)
                                                        .tools(List.of())
                                                        .modelParams(overrides)
                                                        .outputSchema(Report.class)
                                                        .build())
                                        .getModel())
                        .isEqualTo(INCAPABLE_MODEL);
                assertThat(requestedPath.get())
                        .endsWith("/models/" + INCAPABLE_MODEL + ":generateContent");
                assertThat(generationConfig.get().has("responseJsonSchema")).isTrue();
                assertThat(generationConfig.get().get("temperature").doubleValue()).isZero();
                assertThat(generationConfig.get().get("maxOutputTokens").intValue()).isEqualTo(32);

                // The next request uses the setup again, with no temperature.
                assertThat(
                                connection.supportsNativeStructuredOutput(
                                        Report.class, List.of(), setup.getParameters()))
                        .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
                assertThat(
                                setup.chat(
                                                ChatRequest.builder()
                                                        .messages(userMessage())
                                                        .promptArgs(null)
                                                        .tools(List.of())
                                                        .outputSchema(Report.class)
                                                        .build())
                                        .getModel())
                        .isEqualTo(CAPABLE_MODEL);
                assertThat(requestedPath.get())
                        .endsWith("/models/" + CAPABLE_MODEL + ":generateContent");
                assertThat(generationConfig.get().has("responseJsonSchema")).isTrue();
                assertThat(generationConfig.get().has("temperature")).isFalse();
                assertThat(generationConfig.get().has("maxOutputTokens")).isFalse();
            } finally {
                connection.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("The query is infeasible exactly when the native branch is skipped")
    void queryAgreesWithTheNativeBranch() {
        // Comparing the answer against what the config ends up carrying, rather than against a
        // literal, is what keeps the query and the branch from drifting in step. The model is
        // capable throughout, so the schema form and the bound tools are what move.
        GeminiChatModelConnection connection = connection();

        for (Object schema :
                Arrays.asList(Report.class, Note.class, Catalog.class, "row<name STRING>", null)) {
            for (List<Tool> tools :
                    Arrays.asList(List.<Tool>of(), List.<Tool>of(new SchemaOnlyTool()), null)) {
                NativeStructuredOutputSupport answer =
                        connection.supportsNativeStructuredOutput(
                                schema, tools, paramsWithModel(CAPABLE_MODEL));

                GenerateContentConfig config =
                        connection.buildConfig(userMessage(), tools, params(), schema);

                assertThat(answer)
                        .as("schema %s, tools %s", schema, tools)
                        .isEqualTo(
                                config.responseJsonSchema().isPresent()
                                        ? NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                                        : NativeStructuredOutputSupport.INFEASIBLE);
            }
        }
    }

    @Test
    @DisplayName("Bound tools make a POJO schema infeasible, an empty or absent list does not")
    void queryFollowsBoundTools() {
        // Pinning the answer itself, not just its agreement with the branch: dropping this
        // conjunct from both would leave the two in agreement. Gemini is the only connection
        // whose answer tools can move.
        GeminiChatModelConnection connection = connection();

        assertThat(
                        connection.supportsNativeStructuredOutput(
                                Report.class, List.of(), paramsWithModel(CAPABLE_MODEL)))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        assertThat(
                        connection.supportsNativeStructuredOutput(
                                Report.class, null, paramsWithModel(CAPABLE_MODEL)))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        assertThat(
                        connection.supportsNativeStructuredOutput(
                                Report.class,
                                List.of(new SchemaOnlyTool()),
                                paramsWithModel(CAPABLE_MODEL)))
                .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
    }

    @Test
    @DisplayName("An undocumented model answers FEASIBLE and its config still carries the schema")
    void querySeparatesCapabilityFromFeasibility() {
        // Folding capability into feasibility would report INFEASIBLE, which a NATIVE policy cannot
        // overrule; folding it into the config would drop a schema that policy chose to send.
        assertThat(
                        connection()
                                .supportsNativeStructuredOutput(
                                        Report.class,
                                        List.of(),
                                        paramsWithModel("gemini-2.5-flash-image")))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        GenerateContentConfig config =
                connection().buildConfig(userMessage(), List.of(), params(), Report.class);

        assertThat(config.responseMimeType()).hasValue("application/json");
        assertThat(nativeSchema(config).path("type").asText()).isEqualTo("object");
    }

    @Test
    @DisplayName("The query reads its tools and parameters without consuming them")
    void queryDoesNotConsumeItsInputs() {
        // buildConfig consumes the keys it recognizes, so a query copying that idiom would leave
        // the builder without them. Both inputs are immutable, so a consuming implementation
        // raises rather than silently differing.
        List<Tool> tools = List.of(new SchemaOnlyTool());
        Map<String, Object> arguments = Map.of("model", CAPABLE_MODEL, "temperature", 0.5);

        connection().supportsNativeStructuredOutput(Report.class, tools, arguments);

        assertThat(tools).hasSize(1);
        assertThat(arguments).isEqualTo(Map.of("model", CAPABLE_MODEL, "temperature", 0.5));
    }
}
