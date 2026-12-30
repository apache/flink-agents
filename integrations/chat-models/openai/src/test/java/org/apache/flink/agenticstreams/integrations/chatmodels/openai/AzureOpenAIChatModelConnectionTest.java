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

package org.apache.flink.agenticstreams.integrations.chatmodels.openai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonField;
import com.openai.core.JsonMissing;
import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.core.RequestOptions;
import com.openai.errors.BadRequestException;
import com.openai.errors.InternalServerException;
import com.openai.http.okhttp.OkHttpClient;
import com.openai.models.ChatModel;
import com.openai.models.ResponseFormatJsonSchema;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.completions.CompletionUsage;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Tests for {@link AzureOpenAIChatModelConnection} using a local HTTP server for gateway requests.
 * Tests against a real Azure OpenAI deployment live in {@link AzureOpenAIChatModelIT}.
 */
class AzureOpenAIChatModelConnectionTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    /** A deployment name is chosen by the user and carries no capability information. */
    private static final String DEPLOYMENT = "my-deployment";

    private static final String CAPABLE_API_VERSION = "2024-08-01-preview";

    private static final String BELOW_FLOOR_API_VERSION = "2024-02-01";

    private static final Map<String, Object> CALLER_RESPONSE_FORMAT = Map.of("type", "json_object");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ResourceDescriptor.Builder connectionDescriptor() {
        return ResourceDescriptor.Builder.newBuilder(
                AzureOpenAIChatModelConnection.class.getName());
    }

    /** A representative POJO output schema. */
    public static class Person {
        public String name;
        public int age;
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
        public String name;
        public Pet pet;
    }

    /** Output schema fixture whose enum constants are deserialized from values other than names. */
    public static class Ticket {
        public Status status;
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

    /** Enum constants deserialized from their {@code @JsonProperty} values. */
    public enum Status {
        @JsonProperty("in-progress")
        IN_PROGRESS,
        @JsonProperty("done")
        DONE
    }

    /** The JSON Schema the request carries, as a JSON tree. */
    private static JsonNode nativeSchema(ChatCompletionCreateParams params) {
        return ObjectMappers.jsonMapper()
                .valueToTree(
                        params.responseFormat()
                                .orElseThrow()
                                .asJsonSchema()
                                .jsonSchemaOrThrow()
                                ._schema());
    }

    /** The JSON Schema the request carries, as the SDK holds it on the response format. */
    private static String nativeSchemaPayload(ChatCompletionCreateParams params) {
        return params.responseFormat()
                .orElseThrow()
                .asJsonSchema()
                .jsonSchemaOrThrow()
                ._schema()
                .toString();
    }

    private static ResourceDescriptor.Builder requiredArguments() {
        return connectionDescriptor()
                .addInitialArgument("api_key", "test-key")
                .addInitialArgument("api_version", CAPABLE_API_VERSION)
                .addInitialArgument("azure_endpoint", "https://example.openai.azure.com");
    }

    private static AzureOpenAIChatModelConnection connection(String apiVersion) {
        return new AzureOpenAIChatModelConnection(
                requiredArguments().addInitialArgument("api_version", apiVersion).build(), NOOP);
    }

    private static AzureOpenAIChatModelConnection connection() {
        return connection(CAPABLE_API_VERSION);
    }

    private static AzureOpenAIChatModelConnection connection(
            String apiVersion, String azureEndpoint, String azureUrlPathMode) {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("api_version", apiVersion)
                        .addInitialArgument("azure_endpoint", azureEndpoint)
                        .addInitialArgument("azure_url_path_mode", azureUrlPathMode)
                        .build();
        return new AzureOpenAIChatModelConnection(desc, NOOP);
    }

    @ParameterizedTest
    @MethodSource("transportOptions")
    void configuresTimeoutAndRetries(
            Object timeout, Object retries, Duration expectedTimeout, int expectedRetries)
            throws Exception {
        ResourceDescriptor descriptor =
                requiredArguments()
                        .addInitialArgument("timeout", timeout)
                        .addInitialArgument("max_retries", retries)
                        .build();
        AzureOpenAIChatModelConnection conn = new AzureOpenAIChatModelConnection(descriptor, NOOP);
        try {
            assertThat(conn.getTimeout()).isEqualTo(expectedTimeout);
            assertThat(conn.getMaxRetries()).isEqualTo(expectedRetries);
            OpenAIClientTestUtils.assertTimeoutConfigured(conn, expectedTimeout);
        } finally {
            conn.close();
        }
    }

    private static Stream<Arguments> transportOptions() {
        return Stream.of(
                Arguments.of(Duration.ZERO, 0, Duration.ZERO, 0),
                Arguments.of(Duration.ofNanos(1_000), "2", Duration.ofMillis(1), 2),
                Arguments.of(120, Integer.MAX_VALUE, Duration.ofMillis(120), Integer.MAX_VALUE),
                Arguments.of("PT1.5S", 1, Duration.ofMillis(1500), 1));
    }

    /**
     * Model params addressing {@link #DEPLOYMENT}. A null {@code modelOfAzureDeployment} omits the
     * key entirely, which is how the setup emits an unset backing model.
     */
    private static Map<String, Object> params(String modelOfAzureDeployment) {
        Map<String, Object> params = new HashMap<>();
        params.put("model", DEPLOYMENT);
        if (modelOfAzureDeployment != null) {
            params.put("model_of_azure_deployment", modelOfAzureDeployment);
        }
        return params;
    }

    private static Map<String, Object> paramsWithCallerResponseFormat(
            String modelOfAzureDeployment) {
        Map<String, Object> params = params(modelOfAzureDeployment);
        params.put("response_format", CALLER_RESPONSE_FORMAT);
        return params;
    }

    private static List<ChatMessage> userMessage() {
        return List.of(new ChatMessage(MessageRole.USER, "hi"));
    }

    @Test
    @DisplayName("Constructor throws when api_key is missing")
    void testConstructorMissingApiKey() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_version", "2024-02-01")
                        .addInitialArgument("azure_endpoint", "https://example.openai.azure.com")
                        .build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("api_key");
    }

    @Test
    @DisplayName("Constructor throws when api_version is missing")
    void testConstructorMissingApiVersion() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("azure_endpoint", "https://example.openai.azure.com")
                        .build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("api_version");
    }

    @Test
    @DisplayName("Constructor throws when azure_endpoint is missing")
    void testConstructorMissingAzureEndpoint() {
        ResourceDescriptor desc =
                connectionDescriptor()
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("api_version", "2024-02-01")
                        .build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("azure_endpoint");
    }

    @Test
    void usesDefaultTimeoutAndRetries() throws Exception {
        AzureOpenAIChatModelConnection conn = connection();
        try {
            assertThat(conn).isInstanceOf(BaseChatModelConnection.class);
            assertThat(conn.getMaxRetries()).isEqualTo(3);
            OpenAIClientTestUtils.assertTimeoutConfigured(conn, Duration.ofSeconds(60));
        } finally {
            conn.close();
        }
    }

    @Test
    void requestTimeoutRoundsUpToSdkPrecision() {
        RequestOptions options =
                OpenAIChatCompletionsUtils.requestOptions(Map.of("timeout", "1 us"));
        assertThat(options.getTimeout().read()).isEqualTo(Duration.ofMillis(1));
    }

    private static Stream<Arguments> invalidConnectionOptions() {
        return Stream.of(
                Arguments.of("api_key", " "),
                Arguments.of("api_key", Map.of("key", "test-key")),
                Arguments.of("api_version", ""),
                Arguments.of("api_version", 2024),
                Arguments.of("azure_endpoint", " "),
                Arguments.of("azure_endpoint", List.of("https://example.openai.azure.com")),
                Arguments.of("azure_url_path_mode", "unknown"),
                Arguments.of("azure_url_path_mode", " "),
                Arguments.of("azure_url_path_mode", new StringBuilder("LEGACY")),
                Arguments.of("azure_url_path_mode", null),
                Arguments.of("timeout", null),
                Arguments.of("timeout", -1),
                Arguments.of("timeout", Duration.ofMillis(Integer.MAX_VALUE).plusMillis(1)),
                Arguments.of("max_retries", null),
                Arguments.of("max_retries", -1),
                Arguments.of("max_retries", 1.0),
                Arguments.of("max_retries", 1.5),
                Arguments.of("max_retries", Double.NaN),
                Arguments.of("max_retries", Double.POSITIVE_INFINITY),
                Arguments.of("max_retries", new BigDecimal("2.0000000000000000000000001")),
                Arguments.of("max_retries", 2147483648L),
                Arguments.of("max_retry", 1),
                Arguments.of("default_headers", Map.of("Api-Key", "test-key")),
                Arguments.of("default_headers", Map.of(1, "test-key")),
                Arguments.of("default_query", Map.of("route", 1)),
                Arguments.of("default_query", Map.of("API-Version", "test-key")));
    }

    @ParameterizedTest
    @MethodSource("invalidConnectionOptions")
    void rejectsInvalidConnectionOptions(String key, Object value) {
        ResourceDescriptor descriptor = requiredArguments().addInitialArgument(key, value).build();
        assertThatThrownBy(() -> new AzureOpenAIChatModelConnection(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key)
                .hasMessageNotContaining("test-key");
    }

    @Test
    void yamlConfiguresLegacyGatewayAndDisablesRetries(@TempDir Path dir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<URI> requests = new CopyOnWriteArrayList<>();
        AtomicReference<Headers> headers = new AtomicReference<>();
        server.createContext(
                "/",
                exchange -> {
                    requests.add(exchange.getRequestURI());
                    headers.set(exchange.getRequestHeaders());
                    // Drain the POST before the bodyless 503 so JDK 11 can reuse the connection.
                    exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                });
        server.start();
        try {
            Path yaml = dir.resolve("agent.yaml");
            Files.writeString(
                    yaml,
                    "agents:\n"
                            + "  - name: example\n"
                            + "    chat_model_connections:\n"
                            + "      - name: connection\n"
                            + "        clazz: azure_openai\n"
                            + "        type: java\n"
                            + "        api_key: test-key\n"
                            + "        api_version: '2024-10-21'\n"
                            + "        azure_endpoint: http://127.0.0.1:"
                            + server.getAddress().getPort()
                            + "\n"
                            + "        azure_url_path_mode: ' legacy '\n"
                            + "        default_headers: {X-Route: shared, X-Region: west}\n"
                            + "        default_query: {route: shared, region: west}\n"
                            + "        timeout: 1500 ms\n"
                            + "        max_retries: '0'\n");
            ResourceDescriptor descriptor =
                    (ResourceDescriptor)
                            YamlLoader.buildAgents(yaml)
                                    .getAgents()
                                    .get("example")
                                    .getResources()
                                    .get(ResourceType.CHAT_MODEL_CONNECTION)
                                    .get("connection");
            AzureOpenAIConnectionConfiguration config =
                    spy(new AzureOpenAIConnectionConfiguration(descriptor.getInitialArguments()));
            OpenAIClient client = config.createClient();
            try (OkHttpClient transport = spy(OkHttpClient.builder().build())) {
                doReturn(client.withOptions(b -> b.httpClient(transport)))
                        .when(config)
                        .createClient();
                AzureOpenAIChatModelConnection conn =
                        new AzureOpenAIChatModelConnection(descriptor, NOOP, config);
                OpenAIClientTestUtils.assertTimeoutConfigured(conn, Duration.ofMillis(1500));
                AzureOpenAIChatModelSetup setup =
                        new AzureOpenAIChatModelSetup(
                                ResourceDescriptor.Builder.newBuilder(
                                                AzureOpenAIChatModelSetup.class.getName())
                                        .addInitialArgument("connection", "connection")
                                        .addInitialArgument("model", DEPLOYMENT)
                                        .addInitialArgument(
                                                "extra_headers", Map.of("X-Route", "setup"))
                                        .addInitialArgument("extra_query", Map.of("route", "setup"))
                                        .addInitialArgument("timeout", "2500 ms")
                                        .build(),
                                TestResourceContexts.fromGetResource((name, type) -> conn));
                setup.open();
                Map<String, Object> call =
                        Map.of(
                                "extra_headers", Map.of("x-region", "east"),
                                "extra_query", Map.of("region", "east"),
                                "timeout", 0);
                Map<String, Object> cleared = new HashMap<>();
                call.keySet().forEach(key -> cleared.put(key, null));
                assertGatewayRequest(setup, call, requests, headers, "shared", "east");
                assertGatewayRequest(setup, cleared, requests, headers, "shared", "west");
                assertGatewayRequest(setup, Map.of(), requests, headers, "setup", "west");

                ArgumentCaptor<RequestOptions> options =
                        ArgumentCaptor.forClass(RequestOptions.class);
                verify(transport, times(3)).execute(any(), options.capture());
                assertThat(options.getAllValues())
                        .extracting(o -> o.getTimeout().read())
                        .containsExactly(
                                Duration.ZERO, Duration.ofMillis(1500), Duration.ofMillis(2500));
                assertThat(options.getAllValues().get(0).getTimeout().connect())
                        .isEqualTo(Duration.ZERO);
            } finally {
                client.close();
            }
        } finally {
            server.stop(0);
        }
    }

    private static void assertGatewayRequest(
            AzureOpenAIChatModelSetup setup,
            Map<String, Object> overrides,
            List<URI> requests,
            AtomicReference<Headers> headers,
            String route,
            String region) {
        requests.clear();
        assertThatThrownBy(
                        () ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(userMessage())
                                                .modelParams(overrides)
                                                .build()))
                .isInstanceOf(InternalServerException.class);
        assertThat(requests).hasSize(1);
        URI uri = requests.get(0);
        assertThat(uri.getPath())
                .isEqualTo("/openai/deployments/" + DEPLOYMENT + "/chat/completions");
        assertThat(uri.getQuery().split("&"))
                .containsExactlyInAnyOrder(
                        "api-version=2024-10-21", "route=" + route, "region=" + region);
        assertThat(headers.get().get("api-key")).containsExactly("test-key");
        assertThat(headers.get().get("X-Region")).containsExactly(region);
        assertThat(headers.get().get("X-Route")).containsExactly(route);
    }

    @ParameterizedTest
    @ValueSource(strings = {"messages", "tools", "output_schema", "additional_kwargs"})
    void directCallsRejectFrameworkFields(String key) {
        Map<String, Object> args = params(null);
        args.put(key, null);
        assertThatThrownBy(() -> connection().buildRequest(userMessage(), List.of(), args, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void nullResponseFormatLeavesNativeSchemaIntact() {
        Map<String, Object> args = params("gpt-4o-mini");
        args.put("response_format", null);
        ChatCompletionCreateParams request =
                connection().buildRequest(userMessage(), List.of(), args, Person.class);
        assertThat(request.responseFormat()).isPresent();
        assertThat(request._additionalBodyProperties()).doesNotContainKey("response_format");
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 2147483648L, 4294967297L})
    void directCallsRejectOutOfRangeTokenLimits(long value) {
        Map<String, Object> args = params(null);
        args.put("max_completion_tokens", value);
        assertThatThrownBy(() -> connection().buildRequest(userMessage(), List.of(), args, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_completion_tokens");
    }

    @Test
    @DisplayName("A provider error reaches the caller as the SDK exception carrying its payload")
    void testProviderErrorPropagatesUnwrapped() throws IOException {
        try (FakeOpenAIErrorEndpoint endpoint = FakeOpenAIErrorEndpoint.rejectingWith400()) {
            // A loopback endpoint is a custom gateway rather than an *.openai.azure.com resource,
            // so LEGACY is what builds the deployment-scoped Azure request path against it.
            AzureOpenAIChatModelConnection connection =
                    connection(CAPABLE_API_VERSION, endpoint.baseUrl(), "LEGACY");

            assertThatThrownBy(() -> connection.chat(userMessage(), List.of(), params(null), null))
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
    @DisplayName("Native response_format json_schema strict applied for a POJO on a capable model")
    void testNativeAppliedForCapableDeploymentModel() {
        ChatCompletionCreateParams request =
                connection()
                        .buildRequest(
                                userMessage(), List.of(), params("gpt-4o-mini"), Person.class);

        assertThat(request.responseFormat()).isPresent();
        ResponseFormatJsonSchema jsonSchema = request.responseFormat().get().asJsonSchema();
        // The wire name is derived from the class, so it identifies the schema without being equal
        // to the class name.
        assertThat(jsonSchema.jsonSchemaOrThrow().nameOrThrow()).contains("Person");
        assertThat(jsonSchema.jsonSchemaOrThrow().strict()).contains(true);
        // Asserting the members rather than only the flags: a schema declaring no properties
        // would satisfy strict() and the derived name while constraining nothing at all.
        assertThat(nativeSchemaPayload(request))
                .contains("name={type=string}")
                .contains("age={type=integer}");
    }

    @Test
    @DisplayName("A polymorphic member is sent as a discriminated union")
    void testPolymorphicMemberSchemaIsSent() {
        // Jackson renders this member as an object declaring no properties, while the schema
        // generator derives the full union the provider accepts. Reading a Jackson-rendered schema
        // here would refuse
        // a request that works.
        ChatCompletionCreateParams request =
                connection()
                        .buildRequest(userMessage(), List.of(), params("gpt-4o-mini"), Owner.class);

        assertThat(nativeSchemaPayload(request))
                .contains("bark={type=string}")
                .contains("meow={type=string}")
                .contains("kind={const=dog}");
    }

    @Test
    @DisplayName("The derived schema lists enum constants the way Jackson deserializes them")
    void derivedSchemaFollowsJacksonEnumValues() throws Exception {
        JsonNode status =
                nativeSchema(
                                connection()
                                        .buildRequest(
                                                userMessage(),
                                                List.of(),
                                                params("gpt-4o-mini"),
                                                Ticket.class))
                        .path("properties")
                        .path("status");

        // Strict mode confines the model to the listed values, so each has to deserialize into
        // the enum. Listed by constant name instead, a plain mapper refuses every value the schema
        // allows.
        List<Status> statuses = new ArrayList<>();
        for (JsonNode value : status.path("enum")) {
            statuses.add(MAPPER.treeToValue(value, Status.class));
        }
        assertThat(statuses).containsExactlyInAnyOrder(Status.values());
    }

    @Test
    @DisplayName("A native request still targets the deployment, not the backing model")
    void testCapableNativeRequestStillTargetsTheDeployment() {
        // Capability is keyed on the backing model, but the provider is still addressed by
        // deployment; substituting one for the other would route the call to a deployment that may
        // not exist on the resource.
        ChatCompletionCreateParams request =
                connection()
                        .buildRequest(
                                userMessage(), List.of(), params("gpt-4o-mini"), Person.class);

        assertThat(request.model()).contains(ChatModel.of(DEPLOYMENT));
    }

    @Test
    @DisplayName("The query judges the model backing the deployment, never the deployment")
    void testQueryJudgesTheBackingModelNotTheDeployment() {
        // The deployment name is chosen by the user, so it is named after a capable model here to
        // show it carries no weight. An unset backing model resolves to nothing at all rather than
        // falling back to that name.
        Map<String, Object> incapableBacking = new HashMap<>();
        incapableBacking.put("model", "gpt-4o-mini");
        incapableBacking.put("model_of_azure_deployment", "gpt-3.5-turbo");
        Map<String, Object> unsetBacking = new HashMap<>();
        unsetBacking.put("model", "gpt-4o-mini");

        assertThat(support(connection(), incapableBacking))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(support(connection(), unsetBacking))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(support(connection(), params("gpt-4o-mini")))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    private static NativeStructuredOutputSupport support(
            AzureOpenAIChatModelConnection connection, Map<String, Object> modelParams) {
        return connection.supportsNativeStructuredOutput(Person.class, List.of(), modelParams);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2024-08-01", "2024-10-21"})
    @DisplayName("Native applied for a bare GA date at or above the floor")
    void testNativeAppliedForGaDateAtOrAboveFloor(String apiVersion) {
        // The documented floor is the preview form 2024-08-01-preview, so these pin that a bare GA
        // date carrying no -preview suffix is admitted, and that 2024-08-01 is the inclusive
        // boundary.
        ChatCompletionCreateParams request =
                connection(apiVersion)
                        .buildRequest(
                                userMessage(), List.of(), params("gpt-4o-mini"), Person.class);

        assertThat(request.responseFormat()).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"v1", "latest"})
    @DisplayName("Native NOT applied for an api-version outside the documented dated form")
    void testNativeNotAppliedForNonDateApiVersion(String apiVersion) {
        // Every one of these sorts above the floor as a string, so only classifying the dated form
        // keeps them out. The v1 literal in particular does not select Azure's v1 endpoint on the
        // default path mode: it is sent as a query parameter on the deployment-scoped
        // chat/completions path.
        ChatCompletionCreateParams request =
                connection(apiVersion)
                        .buildRequest(
                                userMessage(), List.of(), params("gpt-4o-mini"), Person.class);

        assertThat(request.responseFormat()).isEmpty();
    }

    @Test
    @DisplayName("Native NOT applied when the configured api-version predates the floor")
    void testNativeNotAppliedWhenApiVersionBelowFloor() {
        // An absent api-version cannot reach this gate at all: the constructor rejects it, which
        // testConstructorMissingApiVersion pins.
        ChatCompletionCreateParams request =
                connection(BELOW_FLOOR_API_VERSION)
                        .buildRequest(
                                userMessage(), List.of(), params("gpt-4o-mini"), Person.class);

        assertThat(request.responseFormat()).isEmpty();
    }

    @Test
    @DisplayName("Native NOT applied when no output schema is supplied")
    void testNativeNotAppliedWhenSchemaNull() {
        ChatCompletionCreateParams request =
                connection().buildRequest(userMessage(), List.of(), params("gpt-4o-mini"), null);

        assertThat(request.responseFormat()).isEmpty();
    }

    @Test
    @DisplayName("Native NOT applied for a non-POJO schema form (POJO-only scope)")
    void testNativeNotAppliedForNonPojoSchema() {
        // A RowTypeInfo schema arrives wrapped in OutputSchema rather than as a bare POJO Class, so
        // it must not activate native structured output. OutputSchema cannot be instantiated here
        // because RowTypeInfo is not on this module's classpath; any non-Class schema object
        // exercises the same gate.
        Object nonClassSchema = "row<name STRING>";

        ChatCompletionCreateParams request =
                connection()
                        .buildRequest(
                                userMessage(), List.of(), params("gpt-4o-mini"), nonClassSchema);

        assertThat(request.responseFormat()).isEmpty();
    }

    @Test
    @DisplayName("Native NOT applied for a schema reaching a Map or a JsonNode")
    void testNativeNotAppliedForOpenObjectSchema() {
        // Strict mode closes every object, so the native schema would admit only {} for the map or
        // the tree and the model would return that. The prompt path keeps the field's contents.
        for (Class<?> schema : List.of(Tally.class, Note.class)) {
            ChatCompletionCreateParams request =
                    connection()
                            .buildRequest(userMessage(), List.of(), params("gpt-4o-mini"), schema);

            assertThat(request.responseFormat()).as(schema.getSimpleName()).isEmpty();
            assertThat(
                            connection()
                                    .supportsNativeStructuredOutput(
                                            schema, List.of(), params("gpt-4o-mini")))
                    .as(schema.getSimpleName())
                    .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
        }
    }

    @Test
    @DisplayName("Native applied for a POJO even when tools are bound")
    void testNativeAppliedEvenWhenToolsBound() {
        // Azure documents structured outputs as unsupported with parallel function calls, which
        // constrains strict tool schemas rather than the response_format this branch sets, so
        // binding tools does not gate it.
        ChatCompletionCreateParams request =
                connection()
                        .buildRequest(
                                userMessage(),
                                List.of(new StubTool()),
                                params("gpt-4o-mini"),
                                Person.class);

        assertThat(request.responseFormat()).isPresent();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "gpt-5.1",
                "gpt-5.1-chat",
                "gpt-5",
                "gpt-5-mini",
                "gpt-5-nano",
                "o3-mini",
                "o1",
                "gpt-4o-mini",
                "gpt-4.1",
                "gpt-4.1-nano",
                "gpt-4.1-mini",
                "o4-mini",
                "o3"
            })
    @DisplayName("The query recommends native for every documented capable Azure model name")
    void testQueryRecommendsNativeForCapableModels(String model) {
        // The list is the whole allowlist, so dropping an entry is caught rather than only
        // narrowing capability silently.
        assertThat(support(connection(), params(model)))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(
            strings = {
                "gpt-4o",
                "gpt-35-turbo",
                "gpt-4",
                "gpt-4o-2024-08-06",
                "some-unknown-model",
                "gpt-5.1-codex",
                "gpt-5.1-codex-mini",
                "gpt-5-pro",
                "gpt-5-codex",
                "codex-mini",
                "o3-pro"
            })
    @DisplayName("The query reports incapable, Responses-only and empty names feasible only")
    void testQueryReportsIncapableModelsFeasible(String model) {
        // Azure carries model name and model version as separate properties, so a bare gpt-4o may
        // be the 2024-05-13 version, which predates structured-output support. A version-suffixed
        // value such as gpt-4o-2024-08-06 is an OpenAI snapshot name, not a name Azure reports as
        // the model behind a deployment. The codex, gpt-5-pro and o3-pro names do support
        // structured outputs but are served only on the Responses API, so they are incapable on the
        // chat completions API this connection calls.
        assertThat(support(connection(), params(model)))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"gpt-4o-mini", "gpt-3.5-turbo"})
    @DisplayName(
            "A caller-supplied response_format alongside a natively applied schema is rejected")
    void testCallerResponseFormatConflictsWithNativeSchema(String modelOfAzureDeployment) {
        // Both values would otherwise reach the same request, where the additional body property
        // silently competes with the typed response_format the schema produced. A listed, an
        // unlisted and an unset backing model all reach the native branch.
        AzureOpenAIChatModelConnection conn = connection();
        Map<String, Object> args = paramsWithCallerResponseFormat(modelOfAzureDeployment);

        assertThatThrownBy(() -> conn.chat(userMessage(), null, args, Person.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("response_format")
                .hasMessageContaining("Person");
    }

    private static Stream<Arguments> nonNativePaths() {
        return Stream.of(
                Arguments.of(
                        "non_pojo_schema", CAPABLE_API_VERSION, "gpt-4o-mini", "row<name STRING>"),
                Arguments.of("no_output_schema", CAPABLE_API_VERSION, "gpt-4o-mini", null),
                Arguments.of("schema_with_map", CAPABLE_API_VERSION, "gpt-4o-mini", Tally.class),
                Arguments.of(
                        "schema_with_json_node", CAPABLE_API_VERSION, "gpt-4o-mini", Note.class),
                Arguments.of(
                        "api_version_below_floor",
                        BELOW_FLOOR_API_VERSION,
                        "gpt-4o-mini",
                        Person.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonNativePaths")
    @DisplayName("A caller-supplied response_format survives wherever native output is skipped")
    void testCallerResponseFormatSurvivesWhenNativeIsSkipped(
            String label, String apiVersion, String modelOfAzureDeployment, Object outputSchema) {
        // Only the branch that actually sends a schema as response_format may reject the caller's
        // own value, so identical caller code has to keep working along every path that skips it,
        // including the no-schema path taken by any caller that drives response_format itself.
        ChatCompletionCreateParams request =
                connection(apiVersion)
                        .buildRequest(
                                userMessage(),
                                List.of(),
                                paramsWithCallerResponseFormat(modelOfAzureDeployment),
                                outputSchema);

        assertThat(request.responseFormat()).isEmpty();
        assertThat(request._additionalBodyProperties())
                .hasEntrySatisfying(
                        "response_format",
                        value ->
                                assertThat(
                                                value.convert(
                                                        new TypeReference<
                                                                Map<String, Object>>() {}))
                                        .isEqualTo(CALLER_RESPONSE_FORMAT));
    }

    @Test
    @DisplayName("Token metrics label the response with the model backing the deployment")
    void testResponseCarriesBackingModelTokenMetrics() {
        // The deployment name is what the request targets, but usage has to be attributed to the
        // model behind it, which is the only name that identifies what actually ran.
        ChatResult response =
                connection().toResponse(completionWithUsage(11L, 7L), params("gpt-4o-mini"));

        assertThat(response.getModel()).isEqualTo("gpt-4o-mini");
        assertThat(response.getUsage().getPromptTokens()).isEqualTo(11L);
        assertThat(response.getUsage().getCompletionTokens()).isEqualTo(7L);
    }

    @Test
    @DisplayName("Response handling leaves the caller's model params intact")
    void testResponseHandlingDoesNotConsumeCallerModelParams() {
        // The backing model is read from the map the caller owns. Consuming the entry would strip
        // token metrics from every later call that reuses the same map.
        Map<String, Object> callerParams = params("gpt-4o-mini");

        connection().toResponse(completionWithUsage(11L, 7L), callerParams);

        assertThat(callerParams).containsEntry("model_of_azure_deployment", "gpt-4o-mini");
    }

    private static Stream<Arguments> incompleteMetricsInputs() {
        return Stream.of(
                Arguments.of("backing_model_unset", completionWithUsage(11L, 7L), params(null)),
                Arguments.of(
                        "completion_without_usage",
                        completionWithoutUsage(),
                        params("gpt-4o-mini")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("incompleteMetricsInputs")
    @DisplayName("Token metrics are omitted when the backing model or the usage report is absent")
    void testNoTokenMetricsWhenMetricsInputsAreIncomplete(
            String label, ChatCompletion completion, Map<String, Object> modelParams) {
        // Leaving the backing model unset is the documented default, and a completion may arrive
        // without a usage report; both drop the metrics rather than costing the caller the reply.
        ChatResult response = connection().toResponse(completion, modelParams);

        assertThat(response.getMetadata())
                .doesNotContainKeys("model_name", "promptTokens", "completionTokens");
    }

    @Test
    @DisplayName("The finish reason reported by the provider reaches the response extra args")
    void testResponseCarriesFinishReason() {
        ChatResult response =
                connection()
                        .toResponse(
                                completionWithFinishReasonAndUsage(
                                        JsonField.of(ChatCompletion.Choice.FinishReason.LENGTH)),
                                params("gpt-4o-mini"));

        assertThat(response.getFinishReason()).isEqualTo("length");
    }

    @Test
    @DisplayName("A finish reason outside the documented set is stored as received")
    void testResponseCarriesUnknownFinishReasonVerbatim() {
        ChatResult response =
                connection()
                        .toResponse(
                                completionWithFinishReasonAndUsage(
                                        JsonField.of(
                                                ChatCompletion.Choice.FinishReason.of(
                                                        "some_vendor_reason"))),
                                params("gpt-4o-mini"));

        assertThat(response.getFinishReason()).isEqualTo("some_vendor_reason");
    }

    @Test
    @DisplayName("An empty finish reason is recorded rather than discarded")
    void testResponseCarriesEmptyFinishReason() {
        // The choice carries a value, so it is recorded; emptiness is not treated as absence.
        ChatResult response =
                connection()
                        .toResponse(
                                completionWithFinishReasonAndUsage(
                                        JsonField.of(ChatCompletion.Choice.FinishReason.of(""))),
                                params("gpt-4o-mini"));

        assertThat(response.getFinishReason()).isEqualTo("");
    }

    @Test
    @DisplayName("The finish reason is captured independently of the token metrics")
    void testResponseCarriesFinishReasonWithoutTokenMetrics() {
        // The metrics need both a backing model and a usage report, and neither is supplied here,
        // so the absent promptTokens proves that branch did not run and could not have written it.
        ChatResult response =
                connection()
                        .toResponse(
                                completionWithFinishReasonWithoutUsage(
                                        JsonField.of(
                                                ChatCompletion.Choice.FinishReason.TOOL_CALLS)),
                                params(null));

        assertThat(response.getFinishReason()).isEqualTo("tool_calls");
        assertThat(response.getUsage()).isNull();
    }

    private static Stream<Arguments> finishReasonsWithoutAValue() {
        return Stream.of(
                Arguments.of("field_absent", JsonMissing.of()),
                Arguments.of("json_null", JsonValue.from(null)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("finishReasonsWithoutAValue")
    @DisplayName("A choice carrying no finish reason value yields no key and no error")
    void testNoFinishReasonKeyWhenTheChoiceCarriesNoValue(
            String label, JsonField<ChatCompletion.Choice.FinishReason> finishReason) {
        // ChatCompletion.Choice#finishReason throws OpenAIInvalidDataException for both of these
        // inputs, so reading the value has to go through the raw field.
        AzureOpenAIChatModelConnection connection = connection();
        ChatCompletion completion = completionWithFinishReasonAndUsage(finishReason);
        AtomicReference<ChatResult> response = new AtomicReference<>();

        assertThatCode(() -> response.set(connection.toResponse(completion, params("gpt-4o-mini"))))
                .doesNotThrowAnyException();

        assertThat(response.get().getFinishReason()).isNull();
    }

    private static ChatCompletion completionWithFinishReasonAndUsage(
            JsonField<ChatCompletion.Choice.FinishReason> finishReason) {
        return completionBuilder(finishReason)
                .usage(
                        CompletionUsage.builder()
                                .promptTokens(11L)
                                .completionTokens(7L)
                                .totalTokens(18L)
                                .build())
                .build();
    }

    private static ChatCompletion completionWithFinishReasonWithoutUsage(
            JsonField<ChatCompletion.Choice.FinishReason> finishReason) {
        return completionBuilder(finishReason).build();
    }

    private static ChatCompletion completionWithUsage(long promptTokens, long completionTokens) {
        return completionBuilder()
                .usage(
                        CompletionUsage.builder()
                                .promptTokens(promptTokens)
                                .completionTokens(completionTokens)
                                .totalTokens(promptTokens + completionTokens)
                                .build())
                .build();
    }

    private static ChatCompletion completionWithoutUsage() {
        return completionBuilder().build();
    }

    private static ChatCompletion.Builder completionBuilder() {
        return completionBuilder(JsonField.of(ChatCompletion.Choice.FinishReason.STOP));
    }

    private static ChatCompletion.Builder completionBuilder(
            JsonField<ChatCompletion.Choice.FinishReason> finishReason) {
        ChatCompletionMessage message =
                ChatCompletionMessage.builder().content("hi").refusal(Optional.empty()).build();
        return ChatCompletion.builder()
                .id("completion-1")
                .created(0L)
                .model(DEPLOYMENT)
                .addChoice(
                        ChatCompletion.Choice.builder()
                                .finishReason(finishReason)
                                .index(0L)
                                .logprobs(Optional.empty())
                                .message(message)
                                .build());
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
    @DisplayName("The query is infeasible exactly when the native branch is skipped")
    void testQueryAgreesWithTheNativeBranch() {
        // Comparing the answer against what the request ends up carrying, rather than against a
        // literal, is what keeps the query and the branch from drifting in step. The api-version
        // floor, the schema form and the backing model all move.
        for (String apiVersion : List.of(CAPABLE_API_VERSION, BELOW_FLOOR_API_VERSION)) {
            AzureOpenAIChatModelConnection connection = connection(apiVersion);

            for (Object schema :
                    Arrays.asList(
                            Person.class, Tally.class, Note.class, "row<name STRING>", null)) {
                for (List<Tool> tools :
                        Arrays.asList(List.<Tool>of(), List.<Tool>of(new StubTool()), null)) {
                    for (String backing : Arrays.asList("gpt-4o-mini", "gpt-3.5-turbo", null)) {
                        NativeStructuredOutputSupport answer =
                                connection.supportsNativeStructuredOutput(
                                        schema, tools, params(backing));

                        ChatCompletionCreateParams request =
                                connection.buildRequest(
                                        userMessage(), tools, params(backing), schema);

                        NativeStructuredOutputSupport expected =
                                expectedSupport(
                                        schema == Person.class
                                                && apiVersion.equals(CAPABLE_API_VERSION),
                                        "gpt-4o-mini".equals(backing));
                        String label =
                                String.format(
                                        "api-version %s, schema %s, tools %s, backing %s",
                                        apiVersion, schema, tools, backing);

                        assertThat(answer).as(label).isEqualTo(expected);
                        assertThat(request.responseFormat().isPresent())
                                .as(label)
                                .isEqualTo(expected != NativeStructuredOutputSupport.INFEASIBLE);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("The query reports an api-version below the floor infeasible")
    void testQueryFollowsTheApiVersionFloor() {
        // Pinning the answer itself, not just its agreement with the branch: dropping this
        // conjunct from both would leave the two in agreement.
        assertThat(support(connection(CAPABLE_API_VERSION), params("gpt-4o-mini")))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        assertThat(support(connection(BELOW_FLOOR_API_VERSION), params("gpt-4o-mini")))
                .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
    }

    @Test
    @DisplayName(
            "An unlisted backing model answers FEASIBLE and its request still carries the schema")
    void testQuerySeparatesCapabilityFromFeasibility() {
        // Folding capability into feasibility would report INFEASIBLE, which a NATIVE policy cannot
        // overrule; folding it into the request would drop a schema that policy chose to send.
        Map<String, Object> incapable = params("gpt-3.5-turbo");

        assertThat(support(connection(), incapable))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(
                        connection()
                                .buildRequest(userMessage(), List.of(), incapable, Person.class)
                                .responseFormat())
                .isPresent();
    }

    @Test
    @DisplayName("The query reads its tools and parameters without consuming them")
    void testQueryDoesNotConsumeItsInputs() {
        // The request is built from the same tools and parameters the answer was about, and this
        // builder removes the backing model from its own copy, so a query copying that idiom would
        // answer about one request and build another. Both inputs are immutable, so a consuming
        // implementation raises rather than silently differing.
        List<Tool> tools = List.of(new StubTool());
        Map<String, Object> modelParams =
                Map.of("model", DEPLOYMENT, "model_of_azure_deployment", "gpt-4o-mini");

        connection().supportsNativeStructuredOutput(Person.class, tools, modelParams);

        assertThat(tools).hasSize(1);
        assertThat(modelParams)
                .isEqualTo(Map.of("model", DEPLOYMENT, "model_of_azure_deployment", "gpt-4o-mini"));
    }

    /** Minimal tool stub; only its presence in the tools list matters. */
    private static class StubTool extends Tool {
        StubTool() {
            super(new ToolMetadata("add", "adds", "{\"type\":\"object\"}"));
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
}
