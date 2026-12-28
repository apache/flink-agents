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

package org.apache.flink.agenticstreams.integrations.embeddingmodels.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.core.RequestOptions;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import com.openai.models.embeddings.Embedding;
import com.openai.models.embeddings.EmbeddingCreateParams;
import com.openai.models.embeddings.EmbeddingCreateParams.EncodingFormat;
import com.openai.services.blocking.EmbeddingService;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Tests for the parameters of {@link OpenAIEmbeddingModelSetup} and of its requests. */
class OpenAIEmbeddingModelSetupTest {

    private static final String MODEL = "text-embedding-3-small";

    private final EmbeddingService service = mock(EmbeddingService.class);
    private final ArgumentCaptor<RequestOptions> options =
            ArgumentCaptor.forClass(RequestOptions.class);
    private OpenAIEmbeddingModelConnection connection;

    @BeforeEach
    void setUp() {
        OpenAIClient client = mock(OpenAIClient.class);
        when(client.embeddings()).thenReturn(service);
        when(service.create(any(), any())).thenReturn(response());
        connection =
                new OpenAIEmbeddingModelConnection(
                        new ResourceDescriptor(
                                OpenAIEmbeddingModelConnection.class.getName(), Map.of()),
                        TestResourceContexts.fromGetResource((name, type) -> null),
                        client);
    }

    /** Creates an opened setup; a null value is passed on as an explicit null. */
    private OpenAIEmbeddingModelSetup setup(Object... keyValues) throws Exception {
        Map<String, Object> arguments = map("connection", "conn", "model", MODEL);
        arguments.putAll(map(keyValues));
        OpenAIEmbeddingModelSetup setup =
                new OpenAIEmbeddingModelSetup(
                        new ResourceDescriptor(
                                OpenAIEmbeddingModelSetup.class.getName(), arguments),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        return setup;
    }

    private static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    /** Embeds one text through the setup and returns the request the SDK received. */
    private EmbeddingCreateParams request(
            OpenAIEmbeddingModelSetup setup, Map<String, Object> parameters) {
        return captureRequest(() -> setup.embed("hello", parameters));
    }

    /** Embeds one text through the connection directly and returns the request the SDK got. */
    private EmbeddingCreateParams directRequest(Map<String, Object> parameters) {
        return captureRequest(() -> connection.embed(List.of(new TextBlock("hello")), parameters));
    }

    /** Answers the request with one vector and returns the request the SDK received. */
    private EmbeddingCreateParams captureRequest(Runnable call) {
        call.run();
        ArgumentCaptor<EmbeddingCreateParams> captor =
                ArgumentCaptor.forClass(EmbeddingCreateParams.class);
        verify(service).create(captor.capture(), options.capture());
        clearInvocations(service);
        return captor.getValue();
    }

    private static CreateEmbeddingResponse response() {
        return CreateEmbeddingResponse.builder()
                .model(MODEL)
                .usage(
                        CreateEmbeddingResponse.Usage.builder()
                                .promptTokens(1)
                                .totalTokens(1)
                                .build())
                .addData(Embedding.builder().index(0).embedding(List.of(0.5f)).build())
                .build();
    }

    @Test
    void httpOptionsAreSeparateFromBodyFields() throws Exception {
        OpenAIEmbeddingModelSetup setup =
                setup(
                        "extra_headers",
                        Map.of("X-Route", "setup"),
                        "extra_query",
                        Map.of("version", "setup"),
                        "timeout",
                        "1 s",
                        "additional_kwargs",
                        Map.of("timeout", "2500 ms", "user", "batch"));
        EmbeddingCreateParams call =
                request(
                        setup,
                        Map.of(
                                "extra_headers", Map.of("X-Route", "call"),
                                "extra_query", Map.of("q", "call"),
                                "timeout", 0));
        assertThat(call._additionalHeaders().values("X-Route")).containsExactly("call");
        assertThat(call._additionalQueryParams().values("q")).containsExactly("call");
        assertThat(call._additionalBodyProperties()).containsOnlyKeys("user");
        assertThat(options.getValue().getTimeout().connect()).isEqualTo(Duration.ZERO);
        assertThat(options.getValue().getTimeout().read()).isEqualTo(Duration.ZERO);

        EmbeddingCreateParams cleared =
                request(setup, map("extra_headers", null, "extra_query", null, "timeout", null));
        assertThat(cleared._additionalHeaders().isEmpty()).isTrue();
        assertThat(cleared._additionalQueryParams().isEmpty()).isTrue();
        assertThat(options.getValue().getTimeout()).isNull();

        EmbeddingCreateParams restored = request(setup, Map.of());
        assertThat(restored._additionalHeaders().values("X-Route")).containsExactly("setup");
        assertThat(restored._additionalQueryParams().values("version")).containsExactly("setup");
        assertThat(options.getValue().getTimeout().read()).isEqualTo(Duration.ofMillis(2500));
    }

    @Test
    @DisplayName("Omitted options send the float format and nothing else")
    void testDefaultsReachRequest() throws Exception {
        OpenAIEmbeddingModelSetup setup = setup();
        assertThat(setup.getParameters())
                .isEqualTo(map("model", MODEL, "encoding_format", "float"));
        EmbeddingCreateParams request = request(setup, Map.of());
        assertThat(request.modelOrThrow().asString()).isEqualTo(MODEL);
        assertThat(request.encodingFormat()).contains(EncodingFormat.FLOAT);
        assertThat(request.dimensions()).isEmpty();
        assertThat(request.user()).isEmpty();
        assertThat(request._additionalBodyProperties()).isEmpty();
    }

    @Test
    @DisplayName("Setup extras override named parameters before validation")
    void testAdditionalKwargsOverrideNamedParameters() throws Exception {
        OpenAIEmbeddingModelSetup setup =
                setup(
                        "model",
                        " ",
                        "encoding_format",
                        "base64",
                        "dimensions",
                        0,
                        "additional_kwargs",
                        map(
                                "model",
                                "override-model",
                                "encoding_format",
                                "float",
                                "dimensions",
                                "64",
                                "user",
                                "u1",
                                "service_tier",
                                "flex",
                                "omitted",
                                null));
        assertThat(setup.getModel()).isEqualTo("override-model");
        assertThat(setup.getParameters())
                .containsEntry("user", "u1")
                .containsEntry("dimensions", 64)
                .doesNotContainKeys("connection", "additional_kwargs");
        EmbeddingCreateParams request = request(setup, Map.of());
        assertThat(request.modelOrThrow().asString()).isEqualTo("override-model");
        assertThat(request.encodingFormat()).contains(EncodingFormat.FLOAT);
        assertThat(request.dimensions()).contains(64L);
        assertThat(request.user()).isEmpty();
        assertThat(request._additionalBodyProperties())
                .isEqualTo(
                        Map.of(
                                "service_tier",
                                JsonValue.from("flex"),
                                "user",
                                JsonValue.from("u1")));
    }

    @Test
    @DisplayName("A YAML setup can supply the model and replace invalid dimensions via extras")
    void testYamlSetup() throws Exception {
        DescriptorSpec spec =
                new YAMLMapper()
                        .readValue(
                                "name: search\nclazz: openai\ntype: java\nconnection: conn\n"
                                        + "dimensions: 0\nadditional_kwargs:\n"
                                        + "  model: '00123'\n"
                                        + "  dimensions: '512'\n  user: indexer\n",
                                DescriptorSpec.class);
        OpenAIEmbeddingModelSetup setup =
                new OpenAIEmbeddingModelSetup(
                        YamlLoader.buildDescriptor(spec, ResourceType.EMBEDDING_MODEL),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        EmbeddingCreateParams request = request(setup, Map.of("user", "batch"));
        assertThat(setup.getModel()).isEqualTo("00123");
        assertThat(request.modelOrThrow().asString()).isEqualTo("00123");
        assertThat(request.dimensions()).contains(512L);
        assertThat(request._additionalBodyProperties())
                .isEqualTo(Map.of("user", JsonValue.from("batch")));
    }

    @Test
    void rejectsUnquotedNumericModelInYaml() throws Exception {
        DescriptorSpec spec =
                new YAMLMapper()
                        .readValue(
                                "name: search\nclazz: openai\ntype: java\nconnection: conn\nmodel: 123\n",
                                DescriptorSpec.class);
        ResourceDescriptor descriptor =
                YamlLoader.buildDescriptor(spec, ResourceType.EMBEDDING_MODEL);
        assertThatThrownBy(
                        () ->
                                new OpenAIEmbeddingModelSetup(
                                        descriptor,
                                        TestResourceContexts.fromGetResource(
                                                (name, type) -> connection)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model: expected a string");
    }

    @Test
    @DisplayName("Per-call values override the setup key by key and do not change it")
    void testPerCallValuesOverrideSetup() throws Exception {
        OpenAIEmbeddingModelSetup setup =
                setup("dimensions", 8, "additional_kwargs", Map.of("setup_only", 1, "user", "u1"));
        Map<String, Object> before = setup.getParameters();
        EmbeddingCreateParams request =
                request(
                        setup,
                        Map.of(
                                "model",
                                "456",
                                "encoding_format",
                                "base64",
                                "dimensions",
                                "256",
                                "per_call",
                                2,
                                "user",
                                "u2"));
        assertThat(request.modelOrThrow().asString()).isEqualTo("456");
        assertThat(request.encodingFormat()).contains(EncodingFormat.BASE64);
        assertThat(request.dimensions()).contains(256L);
        assertThat(request.user()).isEmpty();
        assertThat(request._additionalBodyProperties())
                .isEqualTo(
                        Map.of(
                                "setup_only", JsonValue.from(1),
                                "per_call", JsonValue.from(2),
                                "user", JsonValue.from("u2")));
        assertThat(setup.getModel()).isEqualTo(MODEL);
        assertThat(setup.getParameters()).isEqualTo(before);
    }

    @Test
    @DisplayName("Flat overrides preserve unrelated extras and clear fields for one call only")
    void testFlatOverridesAndClears() throws Exception {
        Map<String, Integer> custom = Map.of("a", 1, "b", 2);
        OpenAIEmbeddingModelSetup setup =
                setup(
                        "dimensions",
                        8,
                        "additional_kwargs",
                        Map.of("user", "indexer", "custom", custom));
        EmbeddingCreateParams first = request(setup, Map.of("user", "batch"));
        assertThat(first.dimensions()).contains(8L);
        assertThat(first._additionalBodyProperties())
                .isEqualTo(
                        Map.of("user", JsonValue.from("batch"), "custom", JsonValue.from(custom)));

        EmbeddingCreateParams cleared =
                request(setup, map("dimensions", null, "user", null, "custom", Map.of("a", 3)));
        assertThat(cleared.dimensions()).isEmpty();
        assertThat(cleared._additionalBodyProperties())
                .isEqualTo(Map.of("custom", JsonValue.from(Map.of("a", 3))));

        EmbeddingCreateParams next = request(setup, Map.of());
        assertThat(next.dimensions()).contains(8L);
        assertThat(next._additionalBodyProperties())
                .isEqualTo(
                        Map.of(
                                "user",
                                JsonValue.from("indexer"),
                                "custom",
                                JsonValue.from(custom)));
    }

    static Stream<Arguments> convertedPerCallDimensions() {
        // A Python int reaches Java as a Long.
        return Stream.of(
                Arguments.of(Map.of("dimensions", 4L), 4L),
                Arguments.of(Map.of("dimensions", "5"), 5L));
    }

    @ParameterizedTest
    @MethodSource("convertedPerCallDimensions")
    @DisplayName("Per-call values are converted as at creation")
    void testPerCallValuesConverted(Map<String, Object> parameters, long expected)
            throws Exception {
        assertThat(request(setup(), parameters).dimensions()).contains(expected);
    }

    @Test
    @DisplayName("A direct connection call leaves the dimensions range to OpenAI")
    void testDirectConnectionCallLeavesValueRulesToService() throws Exception {
        EmbeddingCreateParams request =
                directRequest(map("model", MODEL, "dimensions", 0, "encoding_format", null));
        assertThat(request.dimensions()).contains(0L);
        assertThat(request.encodingFormat()).contains(EncodingFormat.FLOAT);

        OpenAIEmbeddingModelSetup setup = setup();
        assertThatThrownBy(() -> setup.embed("hello", Map.of("dimensions", 0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dimensions: value is below");
    }

    @Test
    @DisplayName("A direct connection call accepts Long dimensions")
    void testDirectConnectionCallAcceptsLongDimensions() {
        assertThat(directRequest(Map.of("model", MODEL, "dimensions", 4L)).dimensions())
                .contains(4L);
    }

    @Test
    @DisplayName("A direct call sends typed fields and flat extras exactly once")
    void testDirectConnectionCallSendsFlatExtras() throws Exception {
        EmbeddingCreateParams request =
                directRequest(
                        map(
                                "model",
                                "m1",
                                "dimensions",
                                4L,
                                "user",
                                "u",
                                "input_type",
                                "query",
                                "omit",
                                null));
        JsonNode body = ObjectMappers.jsonMapper().valueToTree(request._body());
        assertThat(ObjectMappers.jsonMapper().writeValueAsString(request._body()))
                .containsOnlyOnce("\"input\"")
                .containsOnlyOnce("\"model\"")
                .containsOnlyOnce("\"dimensions\"")
                .containsOnlyOnce("\"encoding_format\"")
                .containsOnlyOnce("\"user\"")
                .containsOnlyOnce("\"input_type\"")
                .doesNotContain("additional_kwargs", "omit");
        assertThat(body.get("input").get(0).asText()).isEqualTo("hello");
        assertThat(body.get("model").asText()).isEqualTo("m1");
        assertThat(body.get("dimensions").asInt()).isEqualTo(4);
        assertThat(body.get("user").asText()).isEqualTo("u");
        assertThat(request._additionalBodyProperties())
                .isEqualTo(
                        Map.of("user", JsonValue.from("u"), "input_type", JsonValue.from("query")));
    }

    static Stream<Arguments> invalidDirectParameters() {
        return Stream.of(
                Arguments.of(
                        map("model", MODEL, "dimensions", "4"), "dimensions: expected an integer"),
                Arguments.of(map("model", MODEL, "input", "secret-value"), "input"),
                Arguments.of(map("model", MODEL, "api_key", "secret-value"), "api_key"),
                Arguments.of(
                        map("model", MODEL, "default_headers", Map.of("X-Key", "secret-value")),
                        "default_headers"),
                Arguments.of(
                        map("model", MODEL, "default_query", Map.of("route", "secret-value")),
                        "default_query"),
                Arguments.of(
                        map("model", MODEL, "meta", new Object()),
                        "value for key 'meta' cannot be sent as JSON"));
    }

    @ParameterizedTest
    @MethodSource("invalidDirectParameters")
    @DisplayName("A direct connection call rejects what it cannot convert before any request")
    void testInvalidDirectCallSendsNoRequest(Map<String, Object> parameters, String message) {
        assertThatThrownBy(() -> connection.embed(List.of(new TextBlock("a")), parameters))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message)
                .hasMessageNotContaining("secret-value")
                .hasNoCause();
        verifyNoInteractions(service);
    }

    static Stream<Arguments> invalidSetupParameters() {
        return Stream.of(
                Arguments.of("model", null, "model: required option is missing"),
                Arguments.of("model", 123, "model: expected a string"),
                Arguments.of("model", " ", "model: value must not be blank"),
                Arguments.of("encoding_format", "hex", "encoding_format: expected one of"),
                Arguments.of("encoding_format", null, "encoding_format: explicit null"),
                Arguments.of("dimensions", 0, "dimensions: value is below"),
                Arguments.of("dimensions", 256.0, "dimensions: "),
                Arguments.of("user", "u1", "Unknown resource parameter: user"),
                Arguments.of("additional_kwargs", null, "additional_kwargs: expected a map"),
                Arguments.of("additional_kwargs", "not-a-map", "additional_kwargs: expected"),
                Arguments.of(
                        "additional_kwargs",
                        Map.of(1, 2),
                        "additional_kwargs: expected string keys"),
                Arguments.of("additional_kwargs", Map.of("input", "secret-value"), "input"),
                Arguments.of("additional_kwargs", Map.of("api_key", "secret-value"), "api_key"),
                Arguments.of(
                        "additional_kwargs",
                        Map.of("additional_kwargs", Map.of()),
                        "additional_kwargs"),
                Arguments.of(
                        "additional_kwargs", Map.of("dimensions", 0), "dimensions: value is below"),
                Arguments.of(
                        "additional_kwargs",
                        Map.of("k", new Object()),
                        "value for key 'k' cannot be sent as JSON"),
                Arguments.of("extra_headers", Map.of("X-Route", 1), "extra_headers"),
                Arguments.of("extra_query", Map.of(1, "secret-value"), "extra_query"),
                Arguments.of("timeout", -1, "timeout"));
    }

    @ParameterizedTest
    @MethodSource("invalidSetupParameters")
    @DisplayName("Invalid and unknown setup parameters fail at creation")
    void testInvalidSetupParameterRejected(String key, Object value, String message) {
        assertThatThrownBy(() -> setup(key, value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message)
                .hasMessageNotContaining("secret-value");
    }

    // The per-call rules are the setup's, so a few values show that they are applied.
    static Stream<Arguments> invalidPerCallParameters() {
        return Stream.of(
                Arguments.of("model", null, "model"),
                Arguments.of("model", 123, "model: expected a string"),
                Arguments.of("model", " ", "model: value must not be blank"),
                Arguments.of("encoding_format", null, "encoding_format: explicit null"),
                Arguments.of("dimensions", 0, "dimensions: value is below"),
                Arguments.of("dimensions", 2147483648L, "dimensions: "),
                Arguments.of("additional_kwargs", null, "additional_kwargs"),
                Arguments.of("additional_kwargs", Map.of(), "additional_kwargs"),
                Arguments.of(
                        "additional_kwargs", Map.of("user", "secret-value"), "additional_kwargs"),
                Arguments.of("input", "secret-value", "input"),
                Arguments.of("connection", "other", "connection"),
                Arguments.of(null, "x", "expected string keys"),
                Arguments.of("timeout", 2147483648L, "timeout"),
                Arguments.of("extra_headers", Map.of("X-Route", 1), "extra_headers"),
                Arguments.of("extra_query", Map.of(1, "secret-value"), "extra_query"),
                Arguments.of("api_key", "secret-value", "api_key"));
    }

    @ParameterizedTest
    @MethodSource("invalidPerCallParameters")
    @DisplayName("An invalid per-call value sends no request")
    void testInvalidPerCallValueSendsNoRequest(String key, Object value, String message)
            throws Exception {
        OpenAIEmbeddingModelSetup setup = setup();
        Throwable error = catchThrowable(() -> setup.embed("hello", map(key, value)));
        assertThat(error)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message)
                .hasMessageNotContaining("secret-value");
        Throwable cause = error.getCause();
        while (cause != null) {
            assertThat(cause.getMessage()).doesNotContain("secret-value");
            cause = cause.getCause();
        }
        verifyNoInteractions(service);
    }

    @Test
    void emptyBatchStillValidatesParameters() throws Exception {
        OpenAIEmbeddingModelSetup setup = setup();
        assertThatThrownBy(() -> setup.embed(List.of(), Map.of("dimensions", 0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dimensions");
        assertThatThrownBy(() -> connection.embed(List.of(), Map.of("model", MODEL, "input", "x")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("input");
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("Nested additional_kwargs validation never echoes secret values or causes")
    void testNestedAdditionalKwargsNeverLeakValues() throws Exception {
        String secret = "{{SECRET_tqk3d2ab}}";
        OpenAIEmbeddingModelSetup setup = setup();
        for (Map<String, Object> parameters :
                List.<Map<String, Object>>of(
                        map("additional_kwargs", map("dimensions", secret)),
                        map("additional_kwargs", map("encoding_format", secret)),
                        map("additional_kwargs", map("input", secret)))) {
            Throwable error = catchThrowable(() -> setup.embed("hello", parameters));
            assertThat(error)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(secret);
            Throwable cause = error.getCause();
            while (cause != null) {
                assertThat(cause.getMessage()).doesNotContain(secret);
                cause = cause.getCause();
            }
        }
        verifyNoInteractions(service);
    }
}
