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

package org.apache.flink.agents.integrations.chatmodels.anthropic;

import com.anthropic.core.ClientOptions;
import com.anthropic.core.ObjectMappers;
import com.anthropic.core.Timeout;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.Model;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.anthropic.models.messages.Usage;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.ReasoningBlock;
import org.apache.flink.agents.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.apache.flink.agents.api.yaml.YamlLoader;
import org.apache.flink.agents.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;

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

import static org.assertj.core.api.Assertions.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;

/**
 * Unit tests for {@link AnthropicChatModelConnection}'s request construction, its native
 * structured-output capability check, and the response conversion that consumes the request. No
 * test issues a request: they inspect what {@code buildRequest} produced, call the capability
 * predicate directly, and feed {@code convertResponse} a hand-built response, so they need no
 * credentials, no network, and no mocking framework.
 */
class AnthropicChatModelConnectionTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /** The continuation an assistant returns after a "{" prefill, and the document it completes. */
    private static final String CONTINUATION = "\"ok\": true}";

    private static final String COMPLETED = "{" + CONTINUATION;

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

    private static Map<String, Object> params(Object jsonPrefill) {
        Map<String, Object> params = new HashMap<>();
        params.put("max_tokens", 256);
        params.put("model", "claude-sonnet-4-20250514");
        if (jsonPrefill != null) {
            params.put("json_prefill", jsonPrefill);
        }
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
                        .serverToolUse(Optional.empty())
                        .serviceTier(Optional.empty())
                        .build();
        return Message.builder()
                .id("msg_test")
                .model(Model.of("claude-sonnet-4-20250514"))
                .addContent(TextBlock.builder().text(text).citations(Optional.empty()).build())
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
                connection()
                        .convertResponse(
                                connection()
                                        .buildRequest(userMessage(), List.of(), params(null), null),
                                textResponse("partial", Optional.of(stopReason)));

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
                connection()
                        .convertResponse(
                                connection()
                                        .buildRequest(userMessage(), List.of(), params(null), null),
                                textResponse("complete"));

        assertThat(response.getFinishReason()).isNull();
    }

    /** True when the built request ends with the prefilled assistant "{" message. */
    private static boolean requestCarriesPrefill(AnthropicChatModelConnection.BuiltRequest built) {
        List<MessageParam> messages = built.params.messages();
        MessageParam last = messages.get(messages.size() - 1);
        return last.role().equals(MessageParam.Role.ASSISTANT)
                && last.content().string().isPresent()
                && "{".equals(last.content().string().get());
    }

    /**
     * Asserts that the recorded decision, the request content, and the converted response all agree
     * with each other and with {@code expectedApplied}.
     *
     * <p>The agreement is the invariant that matters: a decision that does not match what the
     * request actually carries makes the conversion either prepend a stray {@code "{"} or drop a
     * required one, yielding malformed JSON the response gives no sign of.
     */
    private static void assertPrefillDecision(
            Object jsonPrefill, List<Tool> tools, boolean expectedApplied) {
        AnthropicChatModelConnection connection = connection();
        AnthropicChatModelConnection.BuiltRequest built =
                connection.buildRequest(userMessage(), tools, params(jsonPrefill), null);

        assertThat(built.jsonPrefillApplied).isEqualTo(expectedApplied);
        assertThat(requestCarriesPrefill(built)).isEqualTo(expectedApplied);
        assertThat(connection.convertResponse(built, textResponse(CONTINUATION)).getText())
                .isEqualTo(expectedApplied ? COMPLETED : CONTINUATION);
    }

    @Test
    @DisplayName("json_prefill applied when requested with no tools")
    void testPrefillAppliedWithoutTools() {
        assertPrefillDecision(true, List.of(), true);
    }

    @Test
    @DisplayName("json_prefill not applied when tools are present")
    void testPrefillNotAppliedWithTools() {
        assertPrefillDecision(true, List.of(new StubTool()), false);
    }

    @Test
    @DisplayName("json_prefill not applied when the parameter is absent")
    void testPrefillNotAppliedWhenAbsent() {
        assertPrefillDecision(null, List.of(), false);
    }

    @Test
    @DisplayName("json_prefill not applied when the parameter is false")
    void testPrefillNotAppliedWhenFalse() {
        assertPrefillDecision(false, List.of(), false);
    }

    @Test
    @DisplayName("json_prefill applied when the tools list is null")
    void testPrefillAppliedWithNullTools() {
        assertPrefillDecision(true, null, true);
    }

    @Test
    @DisplayName("null model parameters fail before the provider is invoked")
    void testNullModelParamsAreRejected() {
        assertThatThrownBy(() -> connection().buildRequest(userMessage(), List.of(), null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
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

    /**
     * A model the provider documents native structured-output support for.
     *
     * <p>Deliberately a 4.5-generation name, which is the only generation that is both
     * structured-output capable and still accepts a JSON prefill. The output_config tests below
     * assert that a prefill is suppressed; on a 4.6-or-later name the prefill capability guard
     * would suppress it as well, so those assertions would hold even with the output_config
     * suppression removed.
     */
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

    private static Map<String, Object> paramsWithModel(String model, Object jsonPrefill) {
        Map<String, Object> params = params(jsonPrefill);
        params.put("model", model);
        return params;
    }

    private static AnthropicChatModelConnection.BuiltRequest build(
            String model, Object outputSchema, Object jsonPrefill) {
        return connection()
                .buildRequest(
                        userMessage(),
                        List.of(),
                        paramsWithModel(model, jsonPrefill),
                        outputSchema);
    }

    /** The property names of the JSON schema the request carries, or empty when it carries none. */
    private static Set<String> nativeSchemaProperties(
            AnthropicChatModelConnection.BuiltRequest built) {
        return built.params
                .outputConfig()
                .flatMap(OutputConfig::format)
                .map(format -> format.schema()._additionalProperties())
                .map(schema -> schema.get("properties"))
                .map(properties -> MAPPER.convertValue(properties, MAP_TYPE).keySet())
                .orElse(Set.of());
    }

    /** The JSON Schema the request carries, as a JSON tree. */
    private static JsonNode nativeSchema(AnthropicChatModelConnection.BuiltRequest built) {
        return ObjectMappers.jsonMapper()
                .valueToTree(
                        built.params
                                .outputConfig()
                                .flatMap(OutputConfig::format)
                                .orElseThrow()
                                .schema());
    }

    private static List<String> textValues(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asText()));
        return values;
    }

    /** The JSON Schema the request carries, as the SDK holds it on the output config. */
    private static String nativeSchemaPayload(AnthropicChatModelConnection.BuiltRequest built) {
        return built.params
                .outputConfig()
                .flatMap(OutputConfig::format)
                .map(format -> format.schema()._additionalProperties().toString())
                .orElseThrow();
    }

    @Test
    @DisplayName("a POJO schema is sent as output_config")
    void testNativeSchemaApplied() {
        AnthropicChatModelConnection.BuiltRequest built = build(CAPABLE_MODEL, Answer.class, null);

        // Asserting the property name rather than mere presence: an output_config built from the
        // wrong class, or from an empty placeholder, would still be present.
        assertThat(nativeSchemaProperties(built)).containsExactly("verdict");
    }

    @Test
    @DisplayName("no output_config is sent when no schema is supplied")
    void testNativeSchemaNotAppliedWithoutSchema() {
        assertThat(build(CAPABLE_MODEL, null, null).params.outputConfig()).isEmpty();
    }

    @Test
    @DisplayName("The query evaluates the request model")
    void queryEvaluatesRequestModel() {
        AnthropicChatModelConnection connection = connection();

        assertThat(support(connection, paramsWithModel(null, null)))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(support(connection, paramsWithModel("   ", null)))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(support(connection, paramsWithModel(INCAPABLE_MODEL, null)))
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
        return support(connection, paramsWithModel(model, null));
    }

    @Test
    @DisplayName("a schema that is not a Class keeps the prompt fallback")
    void testNonClassSchemaKeepsFallback() {
        // The RowTypeInfo case arrives wrapped rather than as a Class; anything but a Class has no
        // native translation and must degrade rather than fail.
        assertThat(build(CAPABLE_MODEL, "not-a-class", null).params.outputConfig()).isEmpty();
    }

    @Test
    @DisplayName("a schema reaching a Map or a JsonNode keeps the prompt fallback")
    void testOpenObjectSchemaKeepsFallback() {
        // The native schema closes every object, so it would admit only {} for the map or the
        // tree and the model would return that. The prompt path keeps the field's contents, and
        // the json_prefill it relies on with it.
        for (Class<?> schema : List.of(Tally.class, Note.class)) {
            assertThat(build(CAPABLE_MODEL, schema, null).params.outputConfig())
                    .as(schema.getSimpleName())
                    .isEmpty();
            assertThat(build(INCAPABLE_MODEL, schema, true).jsonPrefillApplied)
                    .as(schema.getSimpleName())
                    .isTrue();
            assertThat(
                            connection()
                                    .supportsNativeStructuredOutput(
                                            schema,
                                            List.of(),
                                            paramsWithModel(CAPABLE_MODEL, null)))
                    .as(schema.getSimpleName())
                    .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
        }
    }

    @Test
    @DisplayName("the native path adds no anthropic-beta header")
    void testNativePathSendsNoBetaHeader() {
        // Structured outputs are generally available; the beta header the neighbouring strict_tools
        // path sends must not leak onto this one.
        assertThat(build(CAPABLE_MODEL, Answer.class, null).params._additionalHeaders().names())
                .doesNotContain("anthropic-beta");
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
        assertThat(nativeSchemaPayload(build(CAPABLE_MODEL, Owner.class, null)))
                .contains("bark={type=string}")
                .contains("meow={type=string}")
                .contains("kind={const=dog}");
    }

    @Test
    @DisplayName("the derived schema lists enum constants the way Jackson deserializes them")
    void derivedSchemaFollowsJacksonEnumValues() throws Exception {
        JsonNode properties =
                nativeSchema(build(CAPABLE_MODEL, Ticket.class, null)).path("properties");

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
        JsonNode schema = nativeSchema(build(CAPABLE_MODEL, Draft.class, null));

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
    @DisplayName("a caller-supplied output_config wins and the schema falls back")
    void testCallerOutputConfigWinsOverSchema() {
        Map<String, Object> params = paramsWithModel(CAPABLE_MODEL, true);
        params.put("additional_kwargs", Map.of("output_config", Map.of("format", Map.of())));

        AnthropicChatModelConnection.BuiltRequest built =
                connection().buildRequest(userMessage(), List.of(), params, Answer.class);

        assertThat(built.params.outputConfig()).isEmpty();
        assertThat(built.params._additionalBodyProperties()).containsKey("output_config");
        // The request still carries an output_config, just the caller's, and a prefill alongside
        // one is a combination the provider documents as unsupported.
        assertThat(built.jsonPrefillApplied).isFalse();
        assertThat(requestCarriesPrefill(built)).isFalse();
    }

    @Test
    @DisplayName("a caller-supplied output_config suppresses json_prefill with no schema supplied")
    void testCallerOutputConfigSuppressesPrefillWithoutSchema() {
        // No output schema, so nothing derives an output_config and the caller's is the only one on
        // the request. Asserted on both a capable and an incapable model because suppression
        // follows the config the request carries, not the model's structured-output capability.
        for (String model : List.of(CAPABLE_MODEL, INCAPABLE_MODEL)) {
            Map<String, Object> params = paramsWithModel(model, true);
            params.put("additional_kwargs", Map.of("output_config", Map.of("format", Map.of())));

            AnthropicChatModelConnection.BuiltRequest built =
                    connection().buildRequest(userMessage(), List.of(), params, null);

            assertThat(built.jsonPrefillApplied).as(model).isFalse();
            assertThat(requestCarriesPrefill(built)).as(model).isFalse();
        }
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
        Map<String, Object> modelParams = params(null);
        connection.chat(messages, tools, modelParams);

        assertThat(forwardedSchema.get()).isNotSameAs(notCalled);
        assertThat(forwardedSchema.get()).isNull();
        assertThat(forwardedMessages.get()).isSameAs(messages);
        assertThat(forwardedTools.get()).isSameAs(tools);
        assertThat(forwardedParams.get()).isSameAs(modelParams);
    }

    @Test
    @DisplayName("json_prefill is suppressed when the schema is applied natively")
    void testJsonPrefillSuppressedWhenNativeApplies() {
        // An unlisted model that accepts a prefill: the output_config the request carries is the
        // only reason to suppress it, so suppression keyed on capability would keep it here.
        AnthropicChatModelConnection connection = connection();
        AnthropicChatModelConnection.BuiltRequest built =
                connection.buildRequest(
                        userMessage(),
                        List.of(),
                        paramsWithModel(INCAPABLE_MODEL, true),
                        Answer.class);

        assertThat(built.jsonPrefillApplied).isFalse();
        assertThat(requestCarriesPrefill(built)).isFalse();
        // The provider returns a complete document, so nothing may be prepended to it.
        assertThat(connection.convertResponse(built, textResponse(COMPLETED)).getText())
                .isEqualTo(COMPLETED);
    }

    @Test
    @DisplayName("json_prefill survives when a schema falls back to prompt engineering")
    void testJsonPrefillAppliedWhenSchemaFallsBack() {
        // Suppression keys on whether the schema was applied, not on whether one was supplied.
        // Keying it on the schema instead would strip the prefill the fallback still depends on.
        // A schema that is not a Class has no native translation, so it is supplied but not sent.
        AnthropicChatModelConnection connection = connection();
        AnthropicChatModelConnection.BuiltRequest built =
                connection.buildRequest(
                        userMessage(),
                        List.of(),
                        paramsWithModel(INCAPABLE_MODEL, true),
                        "row<name STRING>");

        assertThat(built.jsonPrefillApplied).isTrue();
        assertThat(requestCarriesPrefill(built)).isTrue();
        assertThat(connection.convertResponse(built, textResponse(CONTINUATION)).getText())
                .isEqualTo(COMPLETED);
    }

    // ---------------------------------------------------------------------------------------
    // JSON prefill model capability
    // ---------------------------------------------------------------------------------------

    /**
     * The models the provider documents as rejecting assistant-message prefilling, in the order the
     * connection lists them. Mirroring that order keeps the two lists comparable side by side, so a
     * name added to one and not the other stands out.
     */
    private static Stream<String> prefillUnsupportedModels() {
        return Stream.of(
                "claude-opus-4-6",
                "claude-opus-4-7",
                "claude-opus-4-8",
                "claude-opus-5",
                "claude-sonnet-4-6",
                "claude-sonnet-5",
                "claude-fable-5",
                "claude-mythos-5",
                "claude-mythos-preview");
    }

    /**
     * Names that accept a prefill. The three 4.5-generation names are the load-bearing ones: they
     * are documented as structured-output capable, so folding the two rules onto one list would
     * silently withdraw the prefill from exactly these models.
     *
     * <p>{@code claude-sonnet-4-5-20250929} is the dated snapshot behind one of those aliases, and
     * {@code claude-3-5-sonnet-latest} stands for every name the list does not mention, which keeps
     * the prefill because only the listed names withdraw it.
     */
    private static Stream<String> prefillSupportedModels() {
        return Stream.of(
                "claude-opus-4-5",
                "claude-sonnet-4-5",
                "claude-haiku-4-5",
                "claude-sonnet-4-5-20250929",
                "claude-sonnet-4-20250514",
                "claude-3-5-sonnet-latest",
                "");
    }

    /**
     * Asserts the prefill decision, the request content and the converted response for a request
     * that asks for the prefill on {@code model} and gives the decision no other reason to go
     * either way: no tools and no output configuration.
     */
    private static void assertPrefillDecisionForModel(String model, boolean expectedApplied) {
        AnthropicChatModelConnection connection = connection();
        AnthropicChatModelConnection.BuiltRequest built =
                connection.buildRequest(
                        userMessage(), List.of(), paramsWithModel(model, true), null);

        assertThat(built.jsonPrefillApplied).isEqualTo(expectedApplied);
        assertThat(requestCarriesPrefill(built)).isEqualTo(expectedApplied);
        assertThat(connection.convertResponse(built, textResponse(CONTINUATION)).getText())
                .isEqualTo(expectedApplied ? COMPLETED : CONTINUATION);
    }

    @ParameterizedTest
    @MethodSource("prefillUnsupportedModels")
    @DisplayName("every model documented as rejecting prefilling reports unsupported")
    void testPrefillUnsupportedModelsReportUnsupported(String model) {
        assertThat(AnthropicChatModelConnection.supportsJsonPrefill(model)).isFalse();
    }

    @ParameterizedTest
    @NullSource
    @MethodSource("prefillSupportedModels")
    @DisplayName("a model outside that list reports prefill supported")
    void testPrefillSupportedModelsReportSupported(String model) {
        assertThat(AnthropicChatModelConnection.supportsJsonPrefill(model)).isTrue();
    }

    @Test
    @DisplayName("json_prefill is suppressed on a model that rejects prefilling")
    void testPrefillSuppressedOnUnsupportedModel() {
        assertPrefillDecisionForModel("claude-opus-4-6", false);
    }

    /**
     * The models the provider documents as rejecting a non-default sampling parameter, in the order
     * the connection lists them. Mirroring that order keeps the two lists comparable side by side,
     * so a name added to one and not the other stands out.
     */
    private static Stream<String> samplingUnsupportedModels() {
        return Stream.of(
                "claude-opus-4-7",
                "claude-opus-4-8",
                "claude-opus-5",
                "claude-sonnet-5",
                "claude-fable-5",
                "claude-mythos-5",
                "claude-mythos-preview");
    }

    /**
     * Names that accept a temperature. The two 4.6-generation names are the load-bearing ones: both
     * reject a prefill, so deriving the sampling rule from the prefill list would strip a
     * temperature the provider still accepts.
     */
    private static Stream<String> samplingSupportedModels() {
        return Stream.of(
                "claude-opus-4-6",
                "claude-sonnet-4-6",
                "claude-opus-4-5",
                "claude-sonnet-4-5",
                "claude-sonnet-4-20250514",
                "claude-3-5-sonnet-latest",
                "");
    }

    /**
     * Builds a request for {@code model} carrying each supplied sampling parameter, so the caller
     * can read back which of them survived. {@code temperature} is a top-level parameter while
     * {@code top_p} and {@code top_k} travel in {@code additional_kwargs}, and a null argument
     * leaves that parameter out of the request entirely.
     */
    private static MessageCreateParams samplingRequest(
            String model, Double temperature, Double topP, Long topK) {
        Map<String, Object> params = paramsWithModel(model, null);
        if (temperature != null) {
            params.put("temperature", temperature);
        }
        Map<String, Object> additionalKwargs = new HashMap<>();
        if (topP != null) {
            additionalKwargs.put("top_p", topP);
        }
        if (topK != null) {
            additionalKwargs.put("top_k", topK);
        }
        params.put("additional_kwargs", additionalKwargs);
        return connection().buildRequest(userMessage(), List.of(), params, null).params;
    }

    /**
     * Builds a request for {@code model} whose temperature arrives through {@code
     * additional_kwargs}, the second route the parameter can reach the request body by.
     */
    private static MessageCreateParams kwargsTemperatureRequest(String model) {
        Map<String, Object> params = paramsWithModel(model, null);
        params.put("additional_kwargs", Map.of("temperature", 0.5d));
        return connection().buildRequest(userMessage(), List.of(), params, null).params;
    }

    /**
     * Builds a request for {@code model} carrying a top-level temperature and a different one in
     * {@code additional_kwargs}, the case where the two routes disagree about the value.
     */
    private static MessageCreateParams competingTemperatureRequest(String model) {
        Map<String, Object> params = paramsWithModel(model, null);
        params.put("temperature", 0.1d);
        params.put("additional_kwargs", Map.of("temperature", 0.5d));
        return connection().buildRequest(userMessage(), List.of(), params, null).params;
    }

    /**
     * A top-level temperature, an {@code additional_kwargs} map and the value the two resolve to.
     * The map wins only when it holds a number, since only a number reaches the request by either
     * route.
     */
    private static Stream<Arguments> temperatureResolutions() {
        return Stream.of(
                Arguments.of(0.1d, Map.of("temperature", 0.5d), 0.5d),
                Arguments.of(0.1d, Map.of("top_p", 0.9d), 0.1d),
                Arguments.of(0.1d, Map.of("temperature", "0.5"), 0.1d),
                Arguments.of(null, Map.of("temperature", 0.5d), 0.5d),
                Arguments.of(0.1d, null, 0.1d));
    }

    @ParameterizedTest
    @MethodSource("samplingUnsupportedModels")
    @DisplayName("every model documented as rejecting sampling parameters reports unsupported")
    void testSamplingUnsupportedModelsReportUnsupported(String model) {
        assertThat(AnthropicChatModelConnection.supportsSamplingParams(model)).isFalse();
    }

    @ParameterizedTest
    @NullSource
    @MethodSource("samplingSupportedModels")
    @DisplayName("a model outside that list reports sampling supported")
    void testSamplingSupportedModelsReportSupported(String model) {
        assertThat(AnthropicChatModelConnection.supportsSamplingParams(model)).isTrue();
    }

    @Test
    @DisplayName("temperature is dropped on a model that rejects sampling parameters")
    void testTemperatureDroppedOnUnsupportedModel() {
        assertThat(samplingRequest("claude-opus-4-7", 0.1d, null, null).temperature()).isEmpty();
    }

    @Test
    @DisplayName("top_p is dropped on a model that rejects sampling parameters")
    void testTopPDroppedOnUnsupportedModel() {
        MessageCreateParams params = samplingRequest("claude-opus-4-7", null, 0.9d, null);

        assertThat(params.topP()).isEmpty();
        // An additional_kwargs key with no case of its own reaches the body as a raw property, so
        // an empty typed field is not on its own proof the parameter was left off the request.
        assertThat(params._additionalBodyProperties()).doesNotContainKey("top_p");
    }

    @Test
    @DisplayName("top_k is dropped on a model that rejects sampling parameters")
    void testTopKDroppedOnUnsupportedModel() {
        MessageCreateParams params = samplingRequest("claude-opus-4-7", null, null, 5L);

        assertThat(params.topK()).isEmpty();
        assertThat(params._additionalBodyProperties()).doesNotContainKey("top_k");
    }

    @Test
    @DisplayName("all three sampling parameters are sent on a model that accepts them")
    void testSamplingParamsSentOnSupportedModel() {
        MessageCreateParams params = samplingRequest("claude-sonnet-4-20250514", 0.1d, 0.9d, 5L);

        assertThat(params.temperature()).contains(0.1d);
        assertThat(params.topP()).contains(0.9d);
        assertThat(params.topK()).contains(5L);
    }

    @Test
    @DisplayName("temperature supplied through additional_kwargs is dropped on a rejecting model")
    void testKwargsTemperatureDroppedOnUnsupportedModel() {
        MessageCreateParams params = kwargsTemperatureRequest("claude-opus-4-7");

        assertThat(params.temperature()).isEmpty();
        // Without a case of its own the key falls to the default branch and reaches the body as a
        // raw property, which serializes to the same "temperature" field the typed setter writes.
        assertThat(params._additionalBodyProperties()).doesNotContainKey("temperature");
    }

    @Test
    @DisplayName("temperature supplied through additional_kwargs is sent on an accepting model")
    void testKwargsTemperatureSentOnSupportedModel() {
        assertThat(kwargsTemperatureRequest("claude-sonnet-4-20250514").temperature())
                .contains(0.5d);
    }

    @Test
    @DisplayName("stop_sequences supplied through additional_kwargs reaches the typed field")
    void testStopSequencesFromAdditionalKwargs() {
        Map<String, Object> params = paramsWithModel("claude-sonnet-4-20250514", null);
        params.put("additional_kwargs", Map.of("stop_sequences", List.of("STOP", "END")));

        MessageCreateParams built =
                connection().buildRequest(userMessage(), List.of(), params, null).params;

        assertThat(built.stopSequences()).contains(List.of("STOP", "END"));
    }

    @ParameterizedTest
    @MethodSource("temperatureResolutions")
    @DisplayName(
            "additional_kwargs overrides the top-level temperature only when it holds a number")
    void testEffectiveTemperature(Object topLevel, Map<String, Object> kwargs, Object expected) {
        assertThat(AnthropicChatModelConnection.effectiveTemperature(topLevel, kwargs))
                .isEqualTo(expected);
    }

    @Test
    @DisplayName("the additional_kwargs temperature is the one an accepting model is sent")
    void testCompetingTemperaturesResolveToKwargsOnSupportedModel() {
        assertThat(competingTemperatureRequest("claude-sonnet-4-20250514").temperature())
                .contains(0.5d);
    }

    @Test
    @DisplayName("neither competing temperature reaches a model that rejects sampling parameters")
    void testCompetingTemperaturesDroppedOnUnsupportedModel() {
        // A rejecting name whose temperature no other test drives through buildRequest. The
        // warning owed for a dropped parameter is tracked per model and parameter for the life of
        // the JVM, so sharing a name would leave this test's meaning dependent on run order.
        MessageCreateParams params = competingTemperatureRequest("claude-opus-4-8");

        assertThat(params.temperature()).isEmpty();
        // An ungated additional_kwargs value reaches the body as a raw property, which serializes
        // to the same "temperature" field the typed setter writes, so the typed field being empty
        // is not on its own proof the parameter was left off the request.
        assertThat(params._additionalBodyProperties()).doesNotContainKey("temperature");
        // One report is owed for the pair and the request spent it, so nothing is left to report.
        // That the request above is what spent it holds only while no other test claims this
        // model name and parameter first; one that did would satisfy this assertion for its own
        // reason and leave nothing here for it to catch.
        assertThat(
                        AnthropicChatModelConnection.samplingWarning(
                                "claude-opus-4-8", "temperature", 0.5d))
                .isEmpty();
    }

    @Test
    @DisplayName(
            "a dropped sampling parameter owes one warning naming the model, parameter and value")
    void testDroppedSamplingParamOwesOneWarningPerParameter() {
        // A name no other test asks a warning for, since the bookkeeping behind it lives for the
        // life of the JVM and a pair already reported would answer empty here.
        String model = "claude-mythos-preview";

        Optional<String> first =
                AnthropicChatModelConnection.samplingWarning(model, "temperature", 0.1d);
        Optional<String> repeat =
                AnthropicChatModelConnection.samplingWarning(model, "temperature", 0.1d);
        Optional<String> other = AnthropicChatModelConnection.samplingWarning(model, "top_p", 0.9d);

        // The message has to identify which request parameter went missing and what it held,
        // because that is the only trace the dropped value leaves.
        assertThat(first).get(as(STRING)).contains(model, "temperature", "0.1");
        // The repeat is silent, but a different parameter is a different fact about the request
        // and owes a report of its own.
        assertThat(repeat).isEmpty();
        assertThat(other).get(as(STRING)).contains(model, "top_p", "0.9");
    }

    @Test
    @DisplayName("a 4.6 model rejects the prefill while keeping its sampling parameters")
    void testSamplingAndPrefillBoundariesDiffer() {
        // The two rules draw different lines, and this model sits between them: the provider
        // withdraws prefilling from 4.6 on but sampling parameters only from 4.7 on. Deriving the
        // sampling rule from the prefill list would drop the temperature here, where the provider
        // still accepts it.
        assertThat(AnthropicChatModelConnection.supportsJsonPrefill("claude-sonnet-4-6")).isFalse();
        assertThat(AnthropicChatModelConnection.supportsSamplingParams("claude-sonnet-4-6"))
                .isTrue();
        assertThat(samplingRequest("claude-sonnet-4-6", 0.1d, null, null).temperature())
                .contains(0.1d);
    }

    @Test
    @DisplayName("json_prefill is applied on a structured-output capable model that accepts it")
    void testPrefillAppliedOnStructuredOutputCapableModel() {
        // The two capability rules draw different lines, and this model sits between them: the
        // provider documents structured-output support from the 4.5 generation on but withdraws
        // prefilling only from 4.6 on. Deriving the prefill rule from the structured-output
        // allowlists would strip the prefill here, where the provider still accepts it.
        assertThat(supportFor("claude-sonnet-4-5"))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);

        assertPrefillDecisionForModel("claude-sonnet-4-5", true);
    }

    /**
     * A temperature value that records whether anything rendered it as text.
     *
     * <p>The report owed for a dropped sampling parameter is assembled with a {@code %s}
     * conversion, so the value it names is whichever one had {@code toString()} called on it. A
     * value that was never rendered was never reported. That is the only handle on the choice from
     * outside the class: a model rejecting sampling parameters is sent neither candidate, so the
     * request itself looks the same whichever one the report picked.
     *
     * <p>Rendering is the measurement, so observing one taints it. A breakpoint that displays this
     * value, or a debug print of it, calls {@code toString()} and makes {@code wasRendered()}
     * answer true regardless of what the code under test did.
     */
    private static final class RecordingTemperature extends Number {
        private final double value;
        private boolean rendered;

        RecordingTemperature(double value) {
            this.value = value;
        }

        boolean wasRendered() {
            return rendered;
        }

        @Override
        public String toString() {
            rendered = true;
            return Double.toString(value);
        }

        @Override
        public int intValue() {
            return (int) value;
        }

        @Override
        public long longValue() {
            return (long) value;
        }

        @Override
        public float floatValue() {
            return (float) value;
        }

        @Override
        public double doubleValue() {
            return value;
        }
    }

    @Test
    @DisplayName("a dropped temperature is reported as the additional_kwargs value it resolved to")
    void testDroppedTemperatureIsReportedAsTheResolvedValue() {
        // A rejecting name no other test builds a request for or asks a temperature report of.
        // The report is owed once per model and parameter for the life of the JVM, so a pair
        // claimed elsewhere first would leave nothing to render here and the first assertion
        // below would fail: a collision surfaces as a failure, not as a test that still passes
        // while pinning less.
        RecordingTemperature topLevel = new RecordingTemperature(0.1d);
        RecordingTemperature override = new RecordingTemperature(0.5d);
        Map<String, Object> params = paramsWithModel("claude-mythos-5", null);
        params.put("temperature", topLevel);
        params.put("additional_kwargs", Map.of("temperature", override));

        connection().buildRequest(userMessage(), List.of(), params, null);

        assertThat(override.wasRendered()).isTrue();
        // The overridden value would have named a setting the request was never going to carry.
        assertThat(topLevel.wasRendered()).isFalse();
    }

    /** Model params on {@code model}, optionally carrying a caller-supplied output_config. */
    private static Map<String, Object> paramsWithCallerOutputConfig(
            String model, boolean supplied) {
        Map<String, Object> params = paramsWithModel(model, null);
        if (supplied) {
            params.put("additional_kwargs", Map.of("output_config", Map.of("format", Map.of())));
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
        // the caller's output_config, the tools and the request model all vary.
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

                        AnthropicChatModelConnection.BuiltRequest built =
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
                        assertThat(built.params.outputConfig().isPresent())
                                .as(label)
                                .isEqualTo(expected != NativeStructuredOutputSupport.INFEASIBLE);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("a caller-supplied output_config makes a POJO schema infeasible")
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
        Map<String, Object> incapable = paramsWithModel(INCAPABLE_MODEL, null);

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
                Map.of(
                        "model",
                        CAPABLE_MODEL,
                        "additional_kwargs",
                        Map.of("output_config", Map.of("format", Map.of())));

        connection().supportsNativeStructuredOutput(Answer.class, tools, modelParams);

        assertThat(tools).hasSize(1);
        assertThat(modelParams).containsKey("additional_kwargs");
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
                                new org.apache.flink.agents.api.chat.messages.TextBlock("answer")));
        ChatMessage restored = ChatMessage.fromMap(message.toMap());
        List<ContentBlockParam> blocks =
                connection()
                        .buildRequest(List.of(restored), List.of(), params(null), null)
                        .params
                        .messages()
                        .get(0)
                        .content()
                        .asBlockParams();
        assertThat(blocks).hasSize(3);
        assertThat(blocks.get(0).asThinking().thinking()).isEqualTo("think");
        assertThat(blocks.get(0).asThinking().signature()).isEqualTo("signed");
        assertThat(blocks.get(1).asRedactedThinking().data()).isEqualTo("opaque");
        assertThat(blocks.get(2).asText().text()).isEqualTo("answer");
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
