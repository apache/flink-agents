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
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.core.ObjectMappers;
import com.openai.errors.BadRequestException;
import com.openai.models.ChatModel;
import com.openai.models.ResponseFormatJsonSchema;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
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
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link OpenAICompletionsConnection}'s native structured-output behavior. These
 * assert the built request body without a live API call by inspecting {@code buildRequest}, and ask
 * the connection's structured-output query directly.
 */
class OpenAICompletionsConnectionTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static final ObjectMapper MAPPER = new ObjectMapper();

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
        public Person author;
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

    private static List<String> textValues(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asText()));
        return values;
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

    private static OpenAICompletionsConnection connection() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(OpenAICompletionsConnection.class.getName())
                        .addInitialArgument("api_key", "test-key")
                        .build();
        return new OpenAICompletionsConnection(desc, NOOP);
    }

    private static OpenAICompletionsConnection connection(String apiBaseUrl) {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(OpenAICompletionsConnection.class.getName())
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("api_base_url", apiBaseUrl)
                        .build();
        return new OpenAICompletionsConnection(desc, NOOP);
    }

    private static Map<String, Object> params(String model) {
        Map<String, Object> params = new HashMap<>();
        params.put("model", model);
        return params;
    }

    private static List<ChatMessage> userMessage() {
        return List.of(new ChatMessage(MessageRole.USER, "hi"));
    }

    @Test
    @DisplayName("Returned audio comes back as a block and goes out again by its ID")
    void testReturnedAudioRoundTrip() throws Exception {
        long expiresAt = java.time.Instant.now().getEpochSecond() + 3600;
        String message =
                "{\"role\":\"assistant\",\"content\":null,\"refusal\":null,\"audio\":{"
                        + "\"id\":\"audio-1\",\"data\":\"aGVsbG8=\",\"expires_at\":"
                        + expiresAt
                        + ",\"transcript\":\"Hello there\"}}";
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingMessage(message)) {
            OpenAICompletionsConnection connection = connection(endpoint.baseUrl());
            Map<String, Object> parameters = params("gpt-4o-audio-preview");
            parameters.put("modalities", List.of("text", "audio"));
            parameters.put("audio", Map.of("voice", "alloy", "format", "mp3"));

            ChatMessage reply = connection.chat(userMessage(), List.of(), parameters).getMessage();

            assertThat(reply.getText()).isEqualTo("Hello there");
            assertThat(reply.getBlocks().get(1).getMetadata())
                    .containsEntry("audio_id", "audio-1")
                    .containsEntry("audio_expires_at", expiresAt);
            assertThat(
                            ((org.apache.flink.agenticstreams.api.chat.messages.AudioBlock)
                                            reply.getBlocks().get(1))
                                    .getMediaType())
                    .isEqualTo("audio/mpeg");
            JsonNode sent = new ObjectMapper().readTree(endpoint.lastRequestBody());
            assertThat(sent.at("/audio/format").asText()).isEqualTo("mp3");
            assertThat(sent.at("/modalities/1").asText()).isEqualTo("audio");

            List<ChatMessage> history = new ArrayList<>(userMessage());
            history.add(reply);
            history.add(new ChatMessage(MessageRole.USER, "again"));
            connection.chat(history, List.of(), parameters);

            JsonNode replayed =
                    new ObjectMapper().readTree(endpoint.lastRequestBody()).at("/messages/1");
            assertThat(replayed.get("role").asText()).isEqualTo("assistant");
            assertThat(replayed.at("/audio/id").asText()).isEqualTo("audio-1");
            assertThat(replayed.has("content")).isFalse();
        }
    }

    @Test
    void rejectsFractionalTokenLimit() {
        Map<String, Object> parameters = params("gpt-4o");
        parameters.put("max_completion_tokens", 2.5);
        assertThatThrownBy(
                        () -> connection().buildRequest(userMessage(), List.of(), parameters, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_completion_tokens");
    }

    @Test
    void timeoutSurvivesDescriptorJsonRoundTripAndConfiguresSdk() throws Exception {
        for (Map.Entry<Duration, Duration> testCase :
                List.of(
                        Map.entry(Duration.ZERO, Duration.ZERO),
                        Map.entry(Duration.ofSeconds(120), Duration.ofSeconds(120)),
                        Map.entry(Duration.ofNanos(1_000), Duration.ofMillis(1)),
                        Map.entry(Duration.ofNanos(1_500_000), Duration.ofMillis(2)),
                        Map.entry(
                                Duration.ofMillis(Integer.MAX_VALUE),
                                Duration.ofMillis(Integer.MAX_VALUE)))) {
            Duration input = testCase.getKey();
            ResourceDescriptor original = timeoutDescriptor(input);
            ResourceDescriptor restored =
                    MAPPER.readValue(MAPPER.writeValueAsString(original), ResourceDescriptor.class);
            assertThat(restored.<String>getArgument("timeout")).isEqualTo(input.toString());
            for (ResourceDescriptor descriptor : List.of(original, restored)) {
                assertTimeoutConfigured(descriptor, testCase.getValue());
            }
        }
    }

    @Test
    void yamlTimeoutReachesSdk(@TempDir Path directory) throws Exception {
        Path yaml = directory.resolve("agent.yaml");
        Files.writeString(
                yaml,
                "agents:\n"
                        + "  - name: example\n"
                        + "    chat_model_connections:\n"
                        + "      - name: connection\n"
                        + "        clazz: openai_completions\n"
                        + "        type: java\n"
                        + "        api_key: test-key\n"
                        + "        timeout: 1500 ms\n");
        ResourceDescriptor descriptor =
                (ResourceDescriptor)
                        YamlLoader.buildAgents(yaml)
                                .getAgents()
                                .get("example")
                                .getResources()
                                .get(ResourceType.CHAT_MODEL_CONNECTION)
                                .get("connection");
        assertTimeoutConfigured(descriptor, Duration.ofMillis(1500));
    }

    @Test
    void timeoutDefaultAndStringsConfigureSdk() throws Exception {
        ResourceDescriptor defaults =
                ResourceDescriptor.Builder.newBuilder(OpenAICompletionsConnection.class.getName())
                        .addInitialArgument("api_key", "test-key")
                        .build();
        assertTimeoutConfigured(defaults, Duration.ofSeconds(60));
        assertTimeoutConfigured(timeoutDescriptor("PT1.5S"), Duration.ofMillis(1500));
        assertTimeoutConfigured(timeoutDescriptor("1500 us"), Duration.ofMillis(2));
    }

    @Test
    void unitlessTimeoutUsesMilliseconds() throws Exception {
        for (Object input : List.of(120, 120L, "120")) {
            ResourceDescriptor original = timeoutDescriptor(input);
            ResourceDescriptor restored =
                    MAPPER.readValue(MAPPER.writeValueAsString(original), ResourceDescriptor.class);
            for (ResourceDescriptor descriptor : List.of(original, restored)) {
                assertTimeoutConfigured(descriptor, Duration.ofMillis(120));
            }
        }
    }

    @Test
    void timeoutRejectsInvalidTypesAndRanges() {
        for (Object input :
                List.of(
                        1.5,
                        "invalid",
                        Duration.ofNanos(1),
                        "1500001 ns",
                        "PT0.001500001S",
                        true,
                        Duration.ofNanos(-1),
                        "-PT0.001S",
                        Duration.ofMillis(Integer.MAX_VALUE).plusNanos(1_000),
                        Duration.ofSeconds(Long.MAX_VALUE))) {
            assertThatThrownBy(
                            () -> new OpenAICompletionsConnection(timeoutDescriptor(input), NOOP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timeout");
        }
    }

    private static void assertTimeoutConfigured(ResourceDescriptor descriptor, Duration expected)
            throws Exception {
        OpenAICompletionsConnection connection = new OpenAICompletionsConnection(descriptor, NOOP);
        try {
            assertThat(connection.getTimeout()).isEqualTo(expected);
            OpenAIClientTestUtils.assertTimeoutConfigured(connection, expected);
        } finally {
            connection.close();
        }
    }

    private static ResourceDescriptor timeoutDescriptor(Object timeout) {
        return ResourceDescriptor.Builder.newBuilder(OpenAICompletionsConnection.class.getName())
                .addInitialArgument("api_key", "test-key")
                .addInitialArgument("timeout", timeout)
                .build();
    }

    @Test
    void testConnectionArgumentValidation() {
        ResourceDescriptor missingKey =
                ResourceDescriptor.Builder.newBuilder(OpenAICompletionsConnection.class.getName())
                        .build();
        assertThatThrownBy(() -> new OpenAICompletionsConnection(missingKey, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("api_key");

        OpenAICompletionsConnection connection =
                new OpenAICompletionsConnection(
                        ResourceDescriptor.Builder.newBuilder(
                                        OpenAICompletionsConnection.class.getName())
                                .addInitialArgument("api_key", "test-key")
                                .addInitialArgument("timeout", Duration.ZERO)
                                .addInitialArgument("max_retries", 0)
                                .build(),
                        NOOP);
        assertThat(connection).isInstanceOf(BaseChatModelConnection.class);
        assertThat(connection.getTimeout()).isEqualTo(Duration.ZERO);
        assertThat(connection.getMaxRetries()).isZero();
        OpenAIClientTestUtils.assertNoTimeoutConfigured(connection);
    }

    @Test
    @DisplayName("A request-building failure reaches the caller as its own type, not a wrapper")
    void testRequestBuildingFailurePropagatesUnwrapped() {
        List<ChatMessage> unsupportedMessage =
                List.of(
                        ChatMessage.assistant(
                                List.of(
                                        org.apache.flink.agenticstreams.api.chat.messages.ImageBlock
                                                .fromUrl(
                                                        "image/png",
                                                        "https://example.com/image.png"))));

        assertThatThrownBy(
                        () ->
                                connection()
                                        .chat(
                                                unsupportedMessage,
                                                List.of(),
                                                params("gpt-4o"),
                                                null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("image");
    }

    @Test
    @DisplayName("A provider error reaches the caller as the SDK exception carrying its payload")
    void testProviderErrorPropagatesUnwrapped() throws IOException {
        try (FakeOpenAIErrorEndpoint endpoint = FakeOpenAIErrorEndpoint.rejectingWith400()) {
            OpenAICompletionsConnection connection = connection(endpoint.baseUrl());

            assertThatThrownBy(
                            () -> connection.chat(userMessage(), List.of(), params("gpt-4o"), null))
                    .isInstanceOfSatisfying(
                            BadRequestException.class,
                            e -> {
                                assertThat(e.statusCode()).isEqualTo(400);
                                assertThat(e.code()).contains(FakeOpenAIErrorEndpoint.ERROR_CODE);
                            })
                    .hasMessageContaining(FakeOpenAIErrorEndpoint.ERROR_MESSAGE);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"length", "some_vendor_reason", ""})
    void testResponseCarriesFinishReasonVerbatim(String reason) throws IOException {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReason(reason)) {
            ChatResult response =
                    connection(endpoint.baseUrl())
                            .chat(userMessage(), List.of(), params("gpt-4o"), null);

            assertThat(response.getFinishReason()).isEqualTo(reason);
        }
    }

    @Test
    @DisplayName("The finish reason is captured independently of the token metrics")
    void testResponseCarriesFinishReasonWithoutUsage() throws IOException {
        // The metrics come from the usage report the response here omits, so the absent
        // promptTokens proves that branch did not run and could not have written the reason.
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingFinishReasonWithoutUsage("tool_calls")) {
            ChatResult response =
                    connection(endpoint.baseUrl())
                            .chat(userMessage(), List.of(), params("gpt-4o"), null);

            assertThat(response.getFinishReason()).isEqualTo("tool_calls");
            assertThat(response.getUsage()).isNull();
        }
    }

    @Test
    @DisplayName("A choice with no finish_reason member yields no key and no error")
    void testNoFinishReasonKeyWhenMemberAbsent() throws IOException {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingNoFinishReasonMember()) {
            assertNoFinishReasonKey(endpoint);
        }
    }

    @Test
    @DisplayName("A choice whose finish_reason is JSON null yields no key and no error")
    void testNoFinishReasonKeyWhenJsonNull() throws IOException {
        try (FakeOpenAICompletionsEndpoint endpoint =
                FakeOpenAICompletionsEndpoint.servingNullFinishReason()) {
            assertNoFinishReasonKey(endpoint);
        }
    }

    private static void assertNoFinishReasonKey(FakeOpenAICompletionsEndpoint endpoint) {
        // ChatCompletion.Choice#finishReason throws OpenAIInvalidDataException for both of these
        // response shapes, so reading the value has to go through the raw field.
        OpenAICompletionsConnection connection = connection(endpoint.baseUrl());
        AtomicReference<ChatResult> response = new AtomicReference<>();

        assertThatCode(
                        () ->
                                response.set(
                                        connection.chat(
                                                userMessage(), List.of(), params("gpt-4o"), null)))
                .doesNotThrowAnyException();

        assertThat(response.get().getFinishReason()).isNull();
    }

    @Test
    @DisplayName("Native response_format json_schema strict applied for a POJO on a capable model")
    void testNativeAppliedForPojoCapableModel() {
        ChatCompletionCreateParams params =
                connection().buildRequest(userMessage(), List.of(), params("gpt-4o"), Person.class);

        assertThat(params.responseFormat()).isPresent();
        ResponseFormatJsonSchema jsonSchema = params.responseFormat().get().asJsonSchema();
        assertThat(jsonSchema.jsonSchemaOrThrow().strict()).contains(true);
        // Asserting the members rather than only the flags: a schema declaring no properties
        // would satisfy strict() and the derived name while constraining nothing at all.
        assertThat(nativeSchemaPayload(params))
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
                connection().buildRequest(userMessage(), List.of(), params("gpt-4o"), Owner.class);

        assertThat(nativeSchemaPayload(request))
                .contains("bark={type=string}")
                .contains("meow={type=string}")
                .contains("kind={const=dog}");
    }

    @Test
    @DisplayName("The derived schema lists enum constants the way Jackson deserializes them")
    void derivedSchemaFollowsJacksonEnumValues() throws Exception {
        JsonNode properties =
                nativeSchema(
                                connection()
                                        .buildRequest(
                                                userMessage(),
                                                List.of(),
                                                params("gpt-4o"),
                                                Ticket.class))
                        .path("properties");

        // Strict mode confines the model to the listed values, so each has to deserialize into
        // the enum. Listed by constant name instead, a plain mapper refuses every value the schema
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
    @DisplayName("The derived schema requires every field and forbids extras at every level")
    void derivedSchemaRequiresEveryFieldAndForbidsExtras() {
        JsonNode schema =
                nativeSchema(
                        connection()
                                .buildRequest(
                                        userMessage(), List.of(), params("gpt-4o"), Draft.class));

        // Strict mode rejects a schema that leaves a property out of the required set or admits
        // additional properties, so the Optional field is required too and admits null instead.
        assertThat(textValues(schema.path("required")))
                .containsExactlyInAnyOrder("title", "note", "author");
        assertThat(textValues(schema.path("properties").path("note").path("type")))
                .contains("null");
        assertThat(schema.path("additionalProperties").asBoolean(true)).isFalse();
        JsonNode author = schema.path("properties").path("author");
        assertThat(textValues(author.path("required"))).containsExactlyInAnyOrder("name", "age");
        assertThat(author.path("additionalProperties").asBoolean(true)).isFalse();
    }

    @Test
    @DisplayName("Native NOT applied when no output schema is supplied")
    void testNativeNotAppliedWhenSchemaNull() {
        ChatCompletionCreateParams params =
                connection().buildRequest(userMessage(), List.of(), params("gpt-4o"), null);

        assertThat(params.responseFormat()).isEmpty();
    }

    @Test
    @DisplayName("The query evaluates the request model")
    void queryEvaluatesRequestModel() {
        for (Map<String, Object> modelParams :
                List.<Map<String, Object>>of(new HashMap<>(), params(null), params("   "))) {
            assertThat(support(connection(), modelParams))
                    .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        }
    }

    @Test
    @DisplayName("The model the query judges is the one the request is issued against")
    void testQueryJudgesTheModelTheBuilderJudges() {
        // The query duplicates the builder's own model resolution rather than centralizing it, so
        // comparing the model it judges with the model the request names is the only thing that
        // keeps the two from drifting apart. Asserting each against a literal would let them drift
        // in step.
        AtomicReference<String> judged = new AtomicReference<>();
        OpenAICompletionsConnection connection =
                new OpenAICompletionsConnection(
                        ResourceDescriptor.Builder.newBuilder(
                                        OpenAICompletionsConnection.class.getName())
                                .addInitialArgument("api_key", "test-key")
                                .build(),
                        NOOP) {
                    @Override
                    protected boolean modelSupportsNativeStructuredOutput(String effectiveModel) {
                        judged.set(effectiveModel);
                        return super.modelSupportsNativeStructuredOutput(effectiveModel);
                    }
                };

        for (Map<String, Object> modelParams :
                List.<Map<String, Object>>of(params("gpt-4o-mini"), params("gpt-4o"))) {
            judged.set(null);
            support(connection, modelParams);
            String queried = judged.get();

            ChatCompletionCreateParams request =
                    connection.buildRequest(userMessage(), List.of(), modelParams, Person.class);

            assertThat(queried).isNotNull();
            assertThat(request.model()).contains(ChatModel.of(queried));
        }
    }

    @Test
    @DisplayName("Native NOT applied for a non-POJO schema form (POJO-only scope)")
    void testNativeNotAppliedForNonPojoSchema() {
        // A RowTypeInfo schema arrives wrapped in OutputSchema (not a bare POJO Class), so it must
        // not activate native structured output; any non-Class schema object exercises the same
        // instanceof gate.
        Object nonClassSchema = "row<name STRING>";

        ChatCompletionCreateParams params =
                connection()
                        .buildRequest(userMessage(), List.of(), params("gpt-4o"), nonClassSchema);

        assertThat(params.responseFormat()).isEmpty();
    }

    @Test
    @DisplayName("Native NOT applied for a schema reaching a Map or a JsonNode")
    void testNativeNotAppliedForOpenObjectSchema() {
        // Strict mode closes every object, so the native schema would admit only {} for the map or
        // the tree and the model would return that. The prompt path keeps the field's contents.
        for (Class<?> schema : List.of(Tally.class, Note.class)) {
            ChatCompletionCreateParams params =
                    connection().buildRequest(userMessage(), List.of(), params("gpt-4o"), schema);

            assertThat(params.responseFormat()).as(schema.getSimpleName()).isEmpty();
            assertThat(
                            connection()
                                    .supportsNativeStructuredOutput(
                                            schema, List.of(), params("gpt-4o")))
                    .as(schema.getSimpleName())
                    .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
        }
    }

    @Test
    @DisplayName("Native applied for a POJO even when tools are bound (no empty-tools gate)")
    void testNativeAppliedEvenWhenToolsBound() {
        ChatCompletionCreateParams params =
                connection()
                        .buildRequest(
                                userMessage(),
                                List.of(new StubTool()),
                                params("gpt-4o"),
                                Person.class);

        assertThat(params.responseFormat()).isPresent();
    }

    @Test
    @DisplayName("The query recommends native for the documented capable models")
    void testQueryRecommendsNativeForCapableModels() {
        for (String model :
                List.of(
                        "gpt-4o",
                        "gpt-4o-2024-08-06",
                        "gpt-4o-2024-11-20",
                        "gpt-4o-mini",
                        "gpt-4o-mini-2024-07-18",
                        "gpt-4o-search-preview",
                        "gpt-4o-search-preview-2025-03-11",
                        "gpt-4o-mini-search-preview",
                        "gpt-4.1",
                        "gpt-4.1-mini",
                        "gpt-5",
                        "gpt-5-mini",
                        "gpt-5-chat-latest",
                        "gpt-6-luna",
                        "gpt-6-sol",
                        "gpt-6.1-terra",
                        "gpt-6.2-astra",
                        "o1",
                        "o1-2024-12-17",
                        "o3",
                        "o3-mini",
                        "o4-mini")) {
            assertThat(support(connection(), params(model)))
                    .as(model)
                    .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        }
    }

    @Test
    @DisplayName(
            "The query reports non-text modality, incapable, pre-cutoff, unknown, empty and null"
                    + " models feasible but not recommended")
    void testQueryReportsIncapableModelsFeasible() {
        // No default model, so an empty or null parameter reaches the capability check unresolved.
        OpenAICompletionsConnection connection =
                new OpenAICompletionsConnection(
                        ResourceDescriptor.Builder.newBuilder(
                                        OpenAICompletionsConnection.class.getName())
                                .addInitialArgument("api_key", "test-key")
                                .build(),
                        NOOP);

        for (String model :
                Arrays.asList(
                        "gpt-3.5-turbo",
                        "gpt-4",
                        "gpt-4-turbo",
                        "gpt-4o-2024-05-13",
                        "gpt-4o-audio-preview",
                        "gpt-4o-mini-audio-preview",
                        "gpt-4o-mini-realtime-preview",
                        "gpt-4o-mini-tts",
                        "gpt-4o-mini-transcribe",
                        "o1-mini",
                        "some-unknown-model",
                        "",
                        null)) {
            assertThat(support(connection, params(model)))
                    .as(String.valueOf(model))
                    .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        }
    }

    private static NativeStructuredOutputSupport support(
            OpenAICompletionsConnection connection, Map<String, Object> modelParams) {
        return connection.supportsNativeStructuredOutput(Person.class, List.of(), modelParams);
    }

    @Test
    @DisplayName("The query is infeasible exactly when the native branch is skipped")
    void testQueryAgreesWithTheNativeBranch() {
        // Comparing the answer against what the request ends up carrying, rather than against a
        // literal, is what keeps the query and the branch from drifting in step. The model is
        // capable in every case, so feasibility alone decides the branch.
        OpenAICompletionsConnection connection = connection();

        for (Object schema :
                Arrays.asList(Person.class, Tally.class, Note.class, "row<name STRING>", null)) {
            for (List<Tool> tools :
                    Arrays.asList(List.<Tool>of(), List.<Tool>of(new StubTool()), null)) {
                NativeStructuredOutputSupport answer =
                        connection.supportsNativeStructuredOutput(schema, tools, params("gpt-4o"));

                ChatCompletionCreateParams request =
                        connection.buildRequest(userMessage(), tools, params("gpt-4o"), schema);

                assertThat(answer)
                        .as("schema %s, tools %s", schema, tools)
                        .isEqualTo(
                                request.responseFormat().isPresent()
                                        ? NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                                        : NativeStructuredOutputSupport.INFEASIBLE);
            }
        }
    }

    @Test
    @DisplayName("An unlisted model answers FEASIBLE and its request still carries the schema")
    void testQuerySeparatesCapabilityFromFeasibility() {
        // gpt-4o-2024-05-13 shares the gpt-4o prefix but predates the cutoff. Folding capability
        // into feasibility would report INFEASIBLE, which a NATIVE policy cannot overrule; folding
        // it into the request would drop a schema that policy chose to send.
        Map<String, Object> incapable = params("gpt-4o-2024-05-13");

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
        // The same tools and parameters go on to build the request the answer was about, so a
        // query that took anything out of either would answer about one request and build another.
        // Both are immutable, so a consuming implementation raises rather than silently differing.
        List<Tool> tools = List.of(new StubTool());
        Map<String, Object> modelParams = Map.of("model", "gpt-4o", "temperature", 0.5);

        connection().supportsNativeStructuredOutput(Person.class, tools, modelParams);

        assertThat(tools).hasSize(1);
        assertThat(modelParams).isEqualTo(Map.of("model", "gpt-4o", "temperature", 0.5));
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

    @Test
    void invalidRequestModelsAreRejected() {
        for (Object model : Arrays.asList(null, "", "   ", 42)) {
            Map<String, Object> parameters = new HashMap<>();
            parameters.put("model", model);
            assertThatThrownBy(
                            () ->
                                    connection()
                                            .buildRequest(
                                                    userMessage(), List.of(), parameters, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("model");
        }
    }
}
