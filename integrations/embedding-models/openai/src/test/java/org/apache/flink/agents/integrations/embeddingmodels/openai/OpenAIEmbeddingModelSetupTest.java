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

package org.apache.flink.agents.integrations.embeddingmodels.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import com.openai.models.embeddings.Embedding;
import com.openai.models.embeddings.EmbeddingCreateParams;
import com.openai.models.embeddings.EmbeddingCreateParams.EncodingFormat;
import com.openai.services.blocking.EmbeddingService;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Tests for the parameters of {@link OpenAIEmbeddingModelSetup} and of its requests. */
class OpenAIEmbeddingModelSetupTest {

    private static final String MODEL = "text-embedding-3-small";

    private final EmbeddingService service = mock(EmbeddingService.class);
    private OpenAIEmbeddingModelConnection connection;

    @BeforeEach
    void setUp() {
        OpenAIClient client = mock(OpenAIClient.class);
        when(client.embeddings()).thenReturn(service);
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
        when(service.create(any(EmbeddingCreateParams.class)))
                .thenReturn(
                        CreateEmbeddingResponse.builder()
                                .model(MODEL)
                                .usage(
                                        CreateEmbeddingResponse.Usage.builder()
                                                .promptTokens(1)
                                                .totalTokens(1)
                                                .build())
                                .addData(
                                        Embedding.builder()
                                                .index(0)
                                                .embedding(List.of(0.5f))
                                                .build())
                                .build());
        call.run();
        ArgumentCaptor<EmbeddingCreateParams> captor =
                ArgumentCaptor.forClass(EmbeddingCreateParams.class);
        verify(service).create(captor.capture());
        return captor.getValue();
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
    @DisplayName("additional_kwargs entries override the named parameters, null clears one")
    void testAdditionalKwargsOverrideNamedParameters() throws Exception {
        OpenAIEmbeddingModelSetup setup =
                setup(
                        "encoding_format",
                        "base64",
                        "dimensions",
                        "256",
                        "additional_kwargs",
                        map(
                                "model",
                                "override-model",
                                "encoding_format",
                                "float",
                                "dimensions",
                                64,
                                "user",
                                "u1",
                                "service_tier",
                                "flex",
                                "omitted",
                                null));
        assertThat(setup.getModel()).isEqualTo("override-model");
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
    @DisplayName("Per-call values override the setup key by key and do not change it")
    void testPerCallValuesOverrideSetup() throws Exception {
        OpenAIEmbeddingModelSetup setup =
                setup("dimensions", 8, "additional_kwargs", Map.of("setup_only", 1));
        Map<String, Object> before = setup.getParameters();
        EmbeddingCreateParams request =
                request(
                        setup,
                        Map.of(
                                "model",
                                "per-call-model",
                                "encoding_format",
                                "base64",
                                "dimensions",
                                "256",
                                "additional_kwargs",
                                Map.of("per_call", 2, "user", "u2")));
        assertThat(request.modelOrThrow().asString()).isEqualTo("per-call-model");
        assertThat(request.encodingFormat()).contains(EncodingFormat.BASE64);
        assertThat(request.dimensions()).contains(256L);
        assertThat(request.user()).isEmpty();
        assertThat(request._additionalBodyProperties())
                .isEqualTo(Map.of("per_call", JsonValue.from(2), "user", JsonValue.from("u2")));
        assertThat(setup.getParameters()).isEqualTo(before);
    }

    @Test
    @DisplayName("A per-call null sends no dimensions")
    void testPerCallNullClearsDimensions() throws Exception {
        EmbeddingCreateParams request = request(setup("dimensions", 8), map("dimensions", null));
        assertThat(request.dimensions()).isEmpty();
    }

    static Stream<Arguments> convertedPerCallDimensions() {
        // A Python int reaches Java as a Long.
        return Stream.of(
                Arguments.of(Map.of("dimensions", 4L), 4L),
                Arguments.of(Map.of("additional_kwargs", Map.of("dimensions", "5")), 5L));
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
    @DisplayName("A direct call sends extras once and ignores unknown parameters")
    void testDirectConnectionCallSendsOneModel() throws Exception {
        EmbeddingCreateParams request =
                directRequest(
                        Map.of(
                                "model",
                                "m1",
                                "user",
                                "ignored",
                                "additional_kwargs",
                                Map.of("user", "u")));
        JsonNode body = ObjectMappers.jsonMapper().valueToTree(request._body());
        assertThat(ObjectMappers.jsonMapper().writeValueAsString(request._body()))
                .containsOnlyOnce("\"model\"")
                .containsOnlyOnce("\"user\"");
        assertThat(body.get("model").asText()).isEqualTo("m1");
        assertThat(body.get("user").asText()).isEqualTo("u");
    }

    static Stream<Arguments> invalidDirectParameters() {
        return Stream.of(
                Arguments.of(
                        map("model", MODEL, "dimensions", "4"), "dimensions: expected an integer"),
                Arguments.of(
                        map("model", MODEL, "additional_kwargs", Map.of("input", "x")),
                        "additional_kwargs: 'input' duplicates a request field"),
                Arguments.of(
                        map("model", MODEL, "additional_kwargs", Map.of("model", "secret-value")),
                        "additional_kwargs: 'model' duplicates a request field"),
                Arguments.of(
                        map("model", MODEL, "additional_kwargs", "secret-value"),
                        "additional_kwargs: expected a map"));
    }

    @ParameterizedTest
    @MethodSource("invalidDirectParameters")
    @DisplayName("A direct connection call rejects what it cannot convert before any request")
    void testInvalidDirectCallSendsNoRequest(Map<String, Object> parameters, String message) {
        for (List<TextBlock> blocks : List.of(List.of(new TextBlock("a")), List.<TextBlock>of())) {
            assertThatThrownBy(() -> connection.embed(blocks, parameters))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(message)
                    .hasMessageNotContaining("secret-value");
        }
        verifyNoInteractions(service);
    }

    static Stream<Arguments> invalidSetupParameters() {
        return Stream.of(
                Arguments.of("model", null, "model: required option is missing"),
                Arguments.of("model", " ", "Embedding model setup model must not be blank."),
                Arguments.of("model", 5, "model: expected a string"),
                Arguments.of("encoding_format", "hex", "encoding_format: expected one of"),
                Arguments.of("encoding_format", null, "encoding_format: explicit null"),
                Arguments.of("dimensions", 0, "dimensions: value is below"),
                Arguments.of("dimensions", 256.0, "dimensions: "),
                Arguments.of("user", "u1", "Unknown resource parameter: user"),
                Arguments.of("additional_kwargs", null, "additional_kwargs: explicit null"),
                Arguments.of("additional_kwargs", "not-a-map", "additional_kwargs: expected"),
                Arguments.of(
                        "additional_kwargs",
                        Map.of(1, 2),
                        "additional_kwargs: expected string keys"),
                Arguments.of(
                        "additional_kwargs",
                        Map.of("input", "x"),
                        "additional_kwargs: 'input' is set by embed()"),
                Arguments.of(
                        "additional_kwargs", Map.of("dimensions", 0), "dimensions: value is below"),
                Arguments.of(
                        "additional_kwargs",
                        Map.of("k", new Object()),
                        "additional_kwargs value for key 'k' cannot be sent as JSON"),
                Arguments.of("timeout", 5, "Unknown resource parameter: timeout"));
    }

    @ParameterizedTest
    @MethodSource("invalidSetupParameters")
    @DisplayName("Invalid and unknown setup parameters fail at creation")
    void testInvalidSetupParameterRejected(String key, Object value, String message) {
        assertThatThrownBy(() -> setup(key, value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);
    }

    // The per-call rules are the setup's, so a few values show that they are applied.
    static Stream<Arguments> invalidPerCallParameters() {
        return Stream.of(
                Arguments.of("model", " ", "model must not be blank"),
                Arguments.of("encoding_format", null, "encoding_format: explicit null"),
                Arguments.of("dimensions", 0, "dimensions: value is below"),
                Arguments.of("additional_kwargs", Map.of("dimensions", "x"), "dimensions: "),
                Arguments.of("user", "u1", "Unknown embedding parameter: user"),
                Arguments.of("additional_kwargs", null, "additional_kwargs: explicit null"),
                Arguments.of(
                        "additional_kwargs",
                        Map.of("input", "x"),
                        "additional_kwargs: 'input' is set by embed()"),
                Arguments.of("connection", "other", "Unknown embedding parameter: connection"),
                // The setup passes a null key through for the connection to reject.
                Arguments.of(null, "x", "Unknown embedding parameter: null"),
                Arguments.of("api_key", "secret-value", "Unknown embedding parameter: api_key"));
    }

    @ParameterizedTest
    @MethodSource("invalidPerCallParameters")
    @DisplayName("An invalid per-call value sends no request, also for an empty batch")
    void testInvalidPerCallValueSendsNoRequest(String key, Object value, String message)
            throws Exception {
        OpenAIEmbeddingModelSetup setup = setup();
        for (List<TextBlock> blocks : List.of(List.of(new TextBlock("a")), List.<TextBlock>of())) {
            Throwable error = catchThrowable(() -> setup.embed(blocks, map(key, value)));
            assertThat(error)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(message)
                    .hasMessageNotContaining("secret-value");
            Throwable cause = error.getCause();
            while (cause != null) {
                assertThat(cause.getMessage()).doesNotContain("secret-value");
                cause = cause.getCause();
            }
        }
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
