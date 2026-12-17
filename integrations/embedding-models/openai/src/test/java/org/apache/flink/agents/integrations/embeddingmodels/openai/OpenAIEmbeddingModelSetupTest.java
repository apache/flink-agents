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

import com.openai.client.OpenAIClient;
import com.openai.core.JsonValue;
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

    /** Embeds one text and returns the request the SDK received. */
    private EmbeddingCreateParams request(
            OpenAIEmbeddingModelSetup setup, Map<String, Object> parameters) {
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
        setup.embed("hello", parameters);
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
        assertThat(request.model().asString()).isEqualTo(MODEL);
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
                        "user",
                        "named-user",
                        "additional_kwargs",
                        map(
                                "model",
                                "override-model",
                                "encoding_format",
                                "float",
                                "dimensions",
                                64,
                                "user",
                                null,
                                "service_tier",
                                "flex",
                                "omitted",
                                null));
        assertThat(setup.getModel()).isEqualTo("override-model");
        EmbeddingCreateParams request = request(setup, Map.of());
        assertThat(request.model().asString()).isEqualTo("override-model");
        assertThat(request.encodingFormat()).contains(EncodingFormat.FLOAT);
        assertThat(request.dimensions()).contains(64L);
        assertThat(request.user()).isEmpty();
        assertThat(request._additionalBodyProperties())
                .isEqualTo(Map.of("service_tier", JsonValue.from("flex")));
    }

    @Test
    @DisplayName("Per-call values override the setup key by key and do not change it")
    void testPerCallValuesOverrideSetup() throws Exception {
        OpenAIEmbeddingModelSetup setup =
                setup("dimensions", 8, "user", "u1", "additional_kwargs", Map.of("setup_only", 1));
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
                                Map.of("per_call", 2)));
        assertThat(request.model().asString()).isEqualTo("per-call-model");
        assertThat(request.encodingFormat()).contains(EncodingFormat.BASE64);
        assertThat(request.dimensions()).contains(256L);
        assertThat(request.user()).contains("u1");
        assertThat(request._additionalBodyProperties())
                .isEqualTo(Map.of("per_call", JsonValue.from(2)));
        assertThat(setup.getParameters()).isEqualTo(before);
    }

    @Test
    @DisplayName("A per-call null sends no dimensions and no user")
    void testPerCallNullClearsDimensionsAndUser() throws Exception {
        EmbeddingCreateParams request =
                request(
                        setup("dimensions", 8, "user", "u1"),
                        map("dimensions", null, "user", null));
        assertThat(request.dimensions()).isEmpty();
        assertThat(request.user()).isEmpty();
    }

    static Stream<Arguments> invalidSetupParameters() {
        return Stream.of(
                Arguments.of("model", null, "model: required option is missing"),
                Arguments.of("model", " ", "Embedding model setup model must not be blank."),
                Arguments.of("model", 5, "model: expected a string"),
                Arguments.of("encoding_format", "hex", "encoding_format: value is not in allowed"),
                Arguments.of("encoding_format", null, "encoding_format: explicit null"),
                Arguments.of("dimensions", 0, "dimensions: value is below"),
                Arguments.of("dimensions", 256.0, "dimensions: "),
                Arguments.of("user", " ", "'user' must be a non-blank string"),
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
                Arguments.of("user", 5, "'user' must be a non-blank string"),
                Arguments.of("additional_kwargs", null, "additional_kwargs: explicit null"),
                Arguments.of(
                        "additional_kwargs",
                        Map.of("input", "x"),
                        "additional_kwargs: 'input' is set by embed()"),
                Arguments.of("connection", "other", "connection: cannot be set for one request"),
                Arguments.of("api_key", "secret-value", "Unknown resource parameter: api_key"));
    }

    @ParameterizedTest
    @MethodSource("invalidPerCallParameters")
    @DisplayName("An invalid per-call value sends no request, also for an empty batch")
    void testInvalidPerCallValueSendsNoRequest(String key, Object value, String message)
            throws Exception {
        OpenAIEmbeddingModelSetup setup = setup();
        for (List<TextBlock> blocks : List.of(List.of(new TextBlock("a")), List.<TextBlock>of())) {
            assertThatThrownBy(() -> setup.embed(blocks, map(key, value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(message)
                    .hasMessageNotContaining("secret-value");
        }
        verifyNoInteractions(service);
    }
}
