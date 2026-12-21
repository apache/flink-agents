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

package org.apache.flink.agents.integrations.embeddingmodels.ollama;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.ollama4j.Ollama;
import io.github.ollama4j.exceptions.OllamaException;
import io.github.ollama4j.models.embed.OllamaEmbedRequest;
import io.github.ollama4j.models.embed.OllamaEmbedResult;
import org.apache.flink.agents.api.annotation.EmbeddingModelConnection;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OllamaEmbeddingModelConnectionTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ResourceDescriptor buildDescriptor() {
        return buildDescriptor("http://localhost:11434");
    }

    private static ResourceDescriptor buildDescriptor(String host) {
        return ResourceDescriptor.Builder.newBuilder(OllamaEmbeddingModelConnection.class.getName())
                .addInitialArgument("host", host)
                .build();
    }

    private static ResourceContext dummyResource =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static OllamaEmbedResult embedResult(String json) throws IOException {
        return JSON.readValue(json, OllamaEmbedResult.class);
    }

    /** Mocks every constructed Ollama client so that embed returns {@code result}. */
    private static MockedConstruction<Ollama> mockClients(OllamaEmbedResult result) {
        return mockConstruction(
                Ollama.class, (mock, context) -> when(mock.embed(any())).thenReturn(result));
    }

    /** Returns the requests the single constructed client received, in order. */
    private static List<OllamaEmbedRequest> capturedRequests(
            MockedConstruction<Ollama> clients, int count) throws OllamaException {
        ArgumentCaptor<OllamaEmbedRequest> requests =
                ArgumentCaptor.forClass(OllamaEmbedRequest.class);
        verify(clients.constructed().get(0), times(count)).embed(requests.capture());
        return requests.getAllValues();
    }

    @Test
    @DisplayName("Create OllamaEmbeddingModelConnection and check embed method")
    void testCreateAndEmbed() {
        OllamaEmbeddingModelConnection conn =
                new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
        assertNotNull(conn);
        // No llamamos a embed porque requiere un servidor Ollama real
    }

    @Test
    @DisplayName("Test EmbeddingModelConnection annotation presence")
    void testAnnotationPresence() {
        assertNull(
                OllamaEmbeddingModelConnection.class.getAnnotation(EmbeddingModelConnection.class));
    }

    @Test
    void testRejectsMediaBeforeAnyRequest() throws Exception {
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection conn =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            ImageBlock image = ImageBlock.fromBase64("image/png", "aGk=");
            assertThrows(UnsupportedContentBlockException.class, () -> conn.embed(image, Map.of()));
            assertThrows(
                    UnsupportedContentBlockException.class,
                    () -> conn.embed(List.of(new TextBlock("first"), image), Map.of()));
            verify(clients.constructed().get(0), never()).embed(any());
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {0, 7})
    void testPreservesServerUsageForSingleAndBatchInputs(Integer reportedCount) throws Exception {
        String usage = reportedCount == null ? "" : ",\"prompt_eval_count\":" + reportedCount;
        OllamaEmbedResult single = embedResult("{\"embeddings\":[[0.1,0.2]]" + usage + "}");
        OllamaEmbedResult batch =
                embedResult("{\"embeddings\":[[0.1,0.2],[0.3,0.4]]" + usage + "}");
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            Ollama client = clients.constructed().get(0);
            when(client.embed(any(OllamaEmbedRequest.class))).thenReturn(single, batch);

            EmbeddingResult<float[]> singleResult =
                    connection.embed("first", Map.of("model", "nomic-embed-text"));
            EmbeddingResult<List<float[]>> batchResult =
                    connection.embed(
                            List.of(new TextBlock("first"), new TextBlock("second")),
                            Map.of("model", "nomic-embed-text"));

            assertArrayEquals(new float[] {0.1f, 0.2f}, singleResult.getEmbeddings());
            assertEquals(2, batchResult.getEmbeddings().size());
            assertArrayEquals(new float[] {0.1f, 0.2f}, batchResult.getEmbeddings().get(0));
            assertArrayEquals(new float[] {0.3f, 0.4f}, batchResult.getEmbeddings().get(1));
            // Preserve the reported value, including the zero default for an omitted field.
            long expected = reportedCount == null ? 0 : reportedCount;
            for (EmbeddingResult<?> result : List.of(singleResult, batchResult)) {
                assertNotNull(result.getTokenUsage());
                assertEquals(expected, result.getTokenUsage().getPromptTokens());
                assertEquals(expected, result.getTokenUsage().getTotalTokens());
            }
            List<OllamaEmbedRequest> requests = capturedRequests(clients, 2);
            assertEquals(List.of("first"), requests.get(0).getInput());
            assertEquals(List.of("first", "second"), requests.get(1).getInput());
        }
    }

    @Test
    void testSetupModelAndPerCallOverrideReachRequest() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            Ollama client = clients.constructed().get(0);
            ResourceContext context = TestResourceContexts.fromGetResource((a, b) -> connection);
            for (Map<String, Object> arguments :
                    List.of(
                            Map.<String, Object>of("connection", "conn"),
                            Map.<String, Object>of(
                                    "connection", "conn", "model", " custom-model "))) {
                OllamaEmbeddingModelSetup setup =
                        new OllamaEmbeddingModelSetup(
                                new ResourceDescriptor(
                                        OllamaEmbeddingModelSetup.class.getName(), arguments),
                                context);
                setup.open();
                setup.embed("first");
                setup.embed("second", Map.of("model", "override-model"));
                setup.embed("third", Map.of("model", 456L));
            }
            List<String> models = new ArrayList<>();
            for (OllamaEmbedRequest request : capturedRequests(clients, 6)) {
                models.add(request.getModel());
            }
            assertEquals(
                    List.of(
                            "nomic-embed-text",
                            "override-model",
                            "456",
                            " custom-model ",
                            "override-model",
                            "456"),
                    models);
            verify(client, never()).pullModel(any());
        }
    }

    @Test
    void testInvalidCallModelsFailBeforeAnyRequest() throws Exception {
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            OllamaEmbeddingModelSetup setup =
                    new OllamaEmbeddingModelSetup(
                            new ResourceDescriptor(
                                    OllamaEmbeddingModelSetup.class.getName(),
                                    Map.of("connection", "conn")),
                            TestResourceContexts.fromGetResource((a, b) -> connection));
            setup.open();
            for (Object model : new Object[] {null, "", "   "}) {
                Map<String, Object> params = new HashMap<>();
                params.put("model", model);
                assertThrows(IllegalArgumentException.class, () -> connection.embed("one", params));
                assertThrows(IllegalArgumentException.class, () -> setup.embed("one", params));
            }
            assertThrows(
                    IllegalArgumentException.class,
                    () -> connection.embed("one", Map.of("model", 42)));
            assertThrows(IllegalArgumentException.class, () -> connection.embed("one", Map.of()));
            verify(clients.constructed().get(0), never()).embed(any());
        }
    }

    // ---------------------------------------------------------------------------------------
    // Contract tests for the declared connection and setup parameters.
    // ---------------------------------------------------------------------------------------

    private static final String EMBED_BODY = "{\"embeddings\":[[0.1]]}";

    private static ResourceDescriptor connectionDescriptor(Map<String, Object> arguments) {
        return new ResourceDescriptor(OllamaEmbeddingModelConnection.class.getName(), arguments);
    }

    private static OllamaEmbeddingModelSetup openSetup(
            OllamaEmbeddingModelConnection connection, Map<String, Object> arguments)
            throws Exception {
        Map<String, Object> all = new HashMap<>(arguments);
        all.putIfAbsent("connection", "conn");
        OllamaEmbeddingModelSetup setup =
                new OllamaEmbeddingModelSetup(
                        new ResourceDescriptor(OllamaEmbeddingModelSetup.class.getName(), all),
                        TestResourceContexts.fromGetResource((a, b) -> connection));
        setup.open();
        return setup;
    }

    @Test
    @DisplayName("a connection without host fails at creation naming host")
    void testConnectionRequiresHost() {
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        connectionDescriptor(Map.of()), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("host:");
        Map<String, Object> explicitNull = new HashMap<>();
        explicitNull.put("host", null);
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        connectionDescriptor(explicitNull), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("host:");
    }

    @Test
    @DisplayName("an empty host is rejected")
    void testConnectionRejectsEmptyHost() {
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        buildDescriptor(""), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("host: expected a non-empty URL");
    }

    static Stream<Object> nonStringHosts() {
        return Stream.of(11434, true);
    }

    @ParameterizedTest
    @MethodSource("nonStringHosts")
    @DisplayName("a non-string host is rejected")
    void testConnectionRejectsNonStringHost(Object host) {
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        connectionDescriptor(Map.of("host", host)), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("host: expected a string");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://ollama.example:11434/base/",
                // URLs are not validated here; ollama4j receives them as given.
                "http://:11434"
            })
    @DisplayName("a non-empty host reaches the ollama4j client unchanged")
    void testHostReachesOllamaClientUnchanged(String host) {
        List<List<?>> arguments = new ArrayList<>();
        try (MockedConstruction<Ollama> clients =
                mockConstruction(
                        Ollama.class, (mock, context) -> arguments.add(context.arguments()))) {
            new OllamaEmbeddingModelConnection(buildDescriptor(host), dummyResource);
            assertThat(clients.constructed()).hasSize(1);
        }
        assertThat(arguments).containsExactly(List.of(host));
    }

    @Test
    @DisplayName("an ollama4j failure is wrapped and keeps its cause")
    void testEmbedFailureKeepsCause() throws Exception {
        OllamaException failure = new OllamaException("404 - model not found");
        try (MockedConstruction<Ollama> clients =
                mockConstruction(
                        Ollama.class,
                        (mock, context) -> when(mock.embed(any())).thenThrow(failure))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            assertThatThrownBy(() -> connection.embed("first", Map.of("model", "m")))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessage("Error generating embeddings for texts")
                    .hasCause(failure);
        }
    }

    static Stream<Arguments> invalidConnectionArguments() {
        return Stream.of(
                Arguments.of("timeout", 60),
                Arguments.of("request_timeout", 10),
                Arguments.of("base_url", "http://localhost:11434"),
                Arguments.of("think", true));
    }

    @ParameterizedTest
    @MethodSource("invalidConnectionArguments")
    @DisplayName("unknown connection parameters fail naming the key")
    void testConnectionRejectsInvalidParams(String key, Object value) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("host", "http://localhost:11434");
        arguments.put(key, value);
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        connectionDescriptor(arguments), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown resource parameter: " + key);
    }

    @Test
    @DisplayName("defaults send truncate=true and no keep_alive or options")
    void testSetupDefaultsReachRequest() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            openSetup(connection, Map.of()).embed("first");

            OllamaEmbedRequest request = capturedRequests(clients, 1).get(0);
            assertThat(request.getModel()).isEqualTo("nomic-embed-text");
            assertThat(request.getTruncate()).isEqualTo(Boolean.TRUE);
            assertThat(request.getKeepAlive()).isNull();
            assertThat(request.getOptions()).isNull();
        }
    }

    @Test
    @DisplayName("setup truncate, keep_alive and additional_kwargs reach the request")
    void testSetupValuesReachRequest() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            OllamaEmbeddingModelSetup setup =
                    openSetup(
                            connection,
                            Map.of(
                                    "model",
                                    "all-minilm",
                                    "truncate",
                                    false,
                                    "keep_alive",
                                    "5m",
                                    "additional_kwargs",
                                    Map.of("num_ctx", 512, "seed", 3)));
            setup.embed("first");

            OllamaEmbedRequest request = capturedRequests(clients, 1).get(0);
            assertThat(request.getModel()).isEqualTo("all-minilm");
            assertThat(request.getTruncate()).isEqualTo(Boolean.FALSE);
            assertThat(request.getKeepAlive()).isEqualTo("5m");
            assertThat(request.getOptions())
                    .containsExactlyInAnyOrderEntriesOf(Map.of("num_ctx", 512, "seed", 3));
        }
    }

    @Test
    @DisplayName("numeric keep_alive is sent as a duration in seconds")
    void testNumericKeepAliveSentAsSeconds() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            OllamaEmbeddingModelSetup setup = openSetup(connection, Map.of("keep_alive", 300));
            setup.embed("first");
            setup.embed("second", Map.of("keep_alive", 1.5));
            connection.embed("third", Map.of("model", "m", "keep_alive", 60.0));

            List<OllamaEmbedRequest> requests = capturedRequests(clients, 3);
            assertThat(requests.get(0).getKeepAlive()).isEqualTo("300s");
            assertThat(requests.get(1).getKeepAlive()).isEqualTo("1.5s");
            assertThat(requests.get(2).getKeepAlive()).isEqualTo("60s");
        }
    }

    @Test
    @DisplayName("additional_kwargs entries override named controls before validation")
    void testAdditionalKwargsOverrideReachRequest() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            OllamaEmbeddingModelSetup setup =
                    openSetup(
                            connection,
                            Map.of(
                                    "model",
                                    " ",
                                    "truncate",
                                    "invalid",
                                    "keep_alive",
                                    Double.POSITIVE_INFINITY,
                                    "additional_kwargs",
                                    Map.of(
                                            "model",
                                            "extra",
                                            "truncate",
                                            false,
                                            "keep_alive",
                                            120,
                                            "num_ctx",
                                            512)));
            assertThat(setup.getModel()).isEqualTo("extra");
            setup.embed("first");

            OllamaEmbedRequest request = capturedRequests(clients, 1).get(0);
            assertThat(request.getModel()).isEqualTo("extra");
            assertThat(request.getTruncate()).isEqualTo(Boolean.FALSE);
            assertThat(request.getKeepAlive()).isEqualTo("120s");
            assertThat(request.getOptions()).containsExactlyEntriesOf(Map.of("num_ctx", 512));
        }
    }

    @Test
    void testFlatOverridesAreConvertedAndIsolatedPerCall() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            OllamaEmbeddingModelSetup setup = openSetup(connection, Map.of("keep_alive", "5m"));
            setup.embed("first", Map.of("truncate", "false", "num_ctx", 2048));
            setup.embed("second", Collections.singletonMap("keep_alive", null));
            setup.embed("third");

            List<OllamaEmbedRequest> requests = capturedRequests(clients, 3);
            assertThat(requests)
                    .extracting(OllamaEmbedRequest::getTruncate)
                    .containsExactly(false, true, true);
            assertThat(requests)
                    .extracting(OllamaEmbedRequest::getKeepAlive)
                    .containsExactly("5m", null, "5m");
            assertThat(requests)
                    .extracting(OllamaEmbedRequest::getOptions)
                    .containsExactly(Map.of("num_ctx", 2048), null, null);
        }
    }

    @Test
    void testDirectConnectionAllowsNullTruncateButNotStrings() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            Map<String, Object> parameters = new HashMap<>(Map.of("model", "m", "num_ctx", 2048));
            parameters.put("truncate", null);
            connection.embed("first", parameters);

            assertThatThrownBy(
                            () ->
                                    connection.embed(
                                            "second", Map.of("model", "m", "truncate", "false")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("truncate");
            OllamaEmbedRequest request = capturedRequests(clients, 1).get(0);
            assertThat(request.getTruncate()).isNull();
            assertThat(request.getOptions()).containsExactlyEntriesOf(Map.of("num_ctx", 2048));
        }
    }

    @Test
    @DisplayName("per-call parameters override setup values")
    void testPerCallOverridesReachRequest() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            OllamaEmbeddingModelSetup setup =
                    openSetup(
                            connection,
                            Map.of(
                                    "truncate",
                                    true,
                                    "keep_alive",
                                    "5m",
                                    "additional_kwargs",
                                    Map.of("num_ctx", 512, "seed", 3)));
            setup.embed(
                    "first",
                    Map.of(
                            "model",
                            "override",
                            "truncate",
                            false,
                            "keep_alive",
                            "-1m",
                            "num_ctx",
                            1024,
                            "temperature",
                            0.5));

            OllamaEmbedRequest request = capturedRequests(clients, 1).get(0);
            assertThat(request.getModel()).isEqualTo("override");
            assertThat(request.getTruncate()).isEqualTo(Boolean.FALSE);
            assertThat(request.getKeepAlive()).isEqualTo("-1m");
            assertThat(request.getOptions())
                    .containsExactlyInAnyOrderEntriesOf(
                            Map.of("num_ctx", 1024, "seed", 3, "temperature", 0.5));
        }
    }

    static Stream<Arguments> invalidCallParameters() {
        return Stream.of(
                Arguments.of("truncate", "yes"),
                Arguments.of("keep_alive", true),
                Arguments.of("keep_alive", Double.NaN));
    }

    @ParameterizedTest
    @MethodSource("invalidCallParameters")
    @DisplayName("wrong-typed per-call truncate or keep_alive fails before any request")
    void testWrongTypedCallParametersFailBeforeAnyRequest(String key, Object value)
            throws Exception {
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            OllamaEmbeddingModelSetup setup = openSetup(connection, Map.of());
            assertThatThrownBy(() -> setup.embed("one", Map.of(key, value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith(key + ":");
            assertThatThrownBy(() -> connection.embed("one", Map.of("model", "m", key, value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith(key + ":");
            verify(clients.constructed().get(0), never()).embed(any());
        }
    }
}
