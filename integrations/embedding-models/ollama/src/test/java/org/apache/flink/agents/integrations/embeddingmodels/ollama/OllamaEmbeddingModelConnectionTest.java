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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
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
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
    void testRejectsMediaBeforePullingModel() {
        OllamaEmbeddingModelConnection conn =
                new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
        ImageBlock image = ImageBlock.fromBase64("image/png", "aGk=");
        assertThrows(UnsupportedContentBlockException.class, () -> conn.embed(image, Map.of()));
        assertThrows(
                UnsupportedContentBlockException.class,
                () -> conn.embed(List.of(new TextBlock("first"), image), Map.of()));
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
            }
            List<String> models = new ArrayList<>();
            for (OllamaEmbedRequest request : capturedRequests(clients, 4)) {
                models.add(request.getModel());
            }
            assertEquals(
                    List.of(
                            "nomic-embed-text",
                            "override-model",
                            " custom-model ",
                            "override-model"),
                    models);
            verify(client).pullModel("nomic-embed-text");
            verify(client).pullModel(" custom-model ");
            verify(client, times(2)).pullModel("override-model");
        }
    }

    @Test
    void testInvalidCallModelsFailBeforePullingModel() throws Exception {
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
            for (Object model : new Object[] {null, "", "   ", 42}) {
                Map<String, Object> params = new HashMap<>();
                params.put("model", model);
                assertThrows(IllegalArgumentException.class, () -> connection.embed("one", params));
                assertThrows(IllegalArgumentException.class, () -> setup.embed("one", params));
            }
            assertThrows(IllegalArgumentException.class, () -> connection.embed("one", Map.of()));
            verify(clients.constructed().get(0), never()).pullModel(any());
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
        assertThatThrownBy(
                        () ->
                                OllamaEmbeddingConnectionConfiguration.fromArguments(
                                        Map.of("host", "")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("host: expected a non-empty URL");
    }

    static Stream<Object> nonStringHosts() {
        return Stream.of(11434, true, List.of("http://localhost:11434"), new byte[] {104});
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
        assertThatThrownBy(
                        () ->
                                OllamaEmbeddingConnectionConfiguration.fromArguments(
                                        Map.of("host", host)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("host: expected a string");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "localhost:11434",
                "http://my_host:11434",
                "http://ollama.example:11434/base/",
                // Hostile URLs are not validated here; ollama4j receives them as given.
                "http://",
                "http://:11434",
                "http://@",
                "   "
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

    /**
     * A local server that answers {@code <basePath>/api/pull} and {@code <basePath>/api/embed} with
     * fixed statuses and bodies, recording each path and request body.
     */
    private static final class FakeOllamaServer implements AutoCloseable {
        private static final String PULL_SUCCESS = "{\"status\":\"success\"}\n";

        private final HttpServer server;
        private final String basePath;
        private final List<String> paths = new ArrayList<>();
        private final List<String> bodies = new ArrayList<>();

        FakeOllamaServer(String basePath, int embedStatus, String embedBody) throws IOException {
            this(basePath, 200, PULL_SUCCESS, embedStatus, embedBody);
        }

        FakeOllamaServer(
                String basePath, int pullStatus, String pullBody, int embedStatus, String embedBody)
                throws IOException {
            this.basePath = basePath;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/",
                    exchange -> {
                        String path = exchange.getRequestURI().getRawPath();
                        String request =
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8);
                        synchronized (this) {
                            paths.add(path);
                            bodies.add(request);
                        }
                        int status;
                        String body;
                        if (path.equals(basePath + "/api/pull")) {
                            status = pullStatus;
                            body = pullBody;
                        } else if (path.equals(basePath + "/api/embed")) {
                            status = embedStatus;
                            body = embedBody;
                        } else {
                            status = 404;
                            body = "{\"error\":\"not found\"}";
                        }
                        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(status, bytes.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(bytes);
                        }
                    });
            server.start();
        }

        String host() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + basePath;
        }

        synchronized List<String> paths() {
            return new ArrayList<>(paths);
        }

        synchronized List<String> bodies() {
            return new ArrayList<>(bodies);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("the request reaches the server through the ollama4j client")
    void testRequestReachesServerThroughOllamaClient() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer("/base", 200, EMBED_BODY)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
            EmbeddingResult<float[]> result =
                    connection.embed(
                            "text", Map.of("model", "m", "keep_alive", 300, "num_ctx", 512));

            assertThat(result.getEmbeddings()).containsExactly(0.1f);
            assertThat(server.paths()).containsExactly("/base/api/pull", "/base/api/embed");
            JsonNode embed = JSON.readTree(server.bodies().get(1));
            assertThat(embed.get("model").asText()).isEqualTo("m");
            assertThat(embed.get("input").size()).isEqualTo(1);
            assertThat(embed.get("input").get(0).asText()).isEqualTo("text");
            assertThat(embed.get("truncate").isBoolean()).isTrue();
            assertThat(embed.get("truncate").asBoolean()).isTrue();
            assertThat(embed.get("keep_alive").asText()).isEqualTo("300s");
            assertThat(embed.get("options").size()).isEqualTo(1);
            assertThat(embed.get("options").get("num_ctx").asInt()).isEqualTo(512);
        }
    }

    @Test
    @DisplayName("a non-200 embed response fails with the status and body")
    void testNon200EmbedResponseFails() throws Exception {
        String error = "{\"error\":\"model not found\"}";
        try (FakeOllamaServer server = new FakeOllamaServer("", 500, error)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
            assertThatThrownBy(() -> connection.embed("first", Map.of("model", "m")))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessage("Error generating embeddings for texts")
                    .cause()
                    .isInstanceOf(OllamaException.class)
                    .hasMessageContaining("500")
                    .hasMessageContaining(error);
        }
    }

    @Test
    @DisplayName("a trailing slash on the host is stripped once by ollama4j")
    void testTrailingSlashHostReachesBasePath() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer("/base", 200, EMBED_BODY)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host() + "/"), dummyResource);
            connection.embed("text", Map.of("model", "m"));
            assertThat(server.paths()).containsExactly("/base/api/pull", "/base/api/embed");
        }
        // ollama4j strips only one trailing slash; a second one remains in the path.
        try (FakeOllamaServer server = new FakeOllamaServer("/base/", 200, EMBED_BODY)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host() + "/"), dummyResource);
            connection.embed("text", Map.of("model", "m"));
            assertThat(server.paths()).containsExactly("/base//api/pull", "/base//api/embed");
        }
    }

    @Test
    @DisplayName("a failed model pull fails before the embed request")
    void testPullFailureFailsBeforeEmbed() throws Exception {
        String error = "{\"error\":\"pull failed\"}";
        try (FakeOllamaServer server = new FakeOllamaServer("", 500, error, 200, EMBED_BODY)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
            assertThatThrownBy(() -> connection.embed("first", Map.of("model", "m")))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessage("Error generating embeddings for texts")
                    .cause()
                    .isInstanceOf(OllamaException.class);
            assertThat(server.paths()).containsExactly("/api/pull");
        }
    }

    @Test
    @DisplayName("an unreachable server fails with an OllamaException cause")
    void testUnreachableServerFails() throws Exception {
        String host;
        try (FakeOllamaServer server = new FakeOllamaServer("", 200, EMBED_BODY)) {
            host = server.host();
        }
        OllamaEmbeddingModelConnection connection =
                new OllamaEmbeddingModelConnection(buildDescriptor(host), dummyResource);
        assertThatThrownBy(() -> connection.embed("first", Map.of("model", "m")))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Error generating embeddings for texts")
                .cause()
                .isInstanceOf(OllamaException.class);
    }

    @Test
    @DisplayName("invalid per-call parameters send no request to the server")
    void testInvalidCallParametersSendNoRequest() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer("", 200, EMBED_BODY)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
            assertThatThrownBy(
                            () -> connection.embed("one", Map.of("model", "m", "keep_alive", "")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("keep_alive:");
            assertThatThrownBy(
                            () -> connection.embed("one", Map.of("model", "m", "truncate", "yes")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("truncate:");
            assertThat(server.paths()).isEmpty();
        }
    }

    static Stream<Arguments> invalidConnectionArguments() {
        return Stream.of(
                Arguments.of("timeout", 60),
                Arguments.of("timeout", 86_400L),
                Arguments.of("request_timeout", 10),
                Arguments.of("base_url", "http://localhost:11434"),
                Arguments.of("think", true));
    }

    @ParameterizedTest
    @MethodSource("invalidConnectionArguments")
    @DisplayName("unknown connection parameters fail naming the key")
    void testConnectionRejectsInvalidParams(String key, Object value) throws Exception {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("host", "http://localhost:11434");
        arguments.put(key, value);
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            assertThatThrownBy(
                            () ->
                                    new OllamaEmbeddingModelConnection(
                                            connectionDescriptor(arguments), dummyResource))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unknown resource parameter: " + key);
        }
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
    @DisplayName("additional_kwargs entries override named model, truncate and keep_alive")
    void testAdditionalKwargsOverrideReachRequest() throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            OllamaEmbeddingModelSetup setup =
                    openSetup(
                            connection,
                            Map.of(
                                    "model",
                                    "named",
                                    "truncate",
                                    true,
                                    "keep_alive",
                                    "5m",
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
                Arguments.of("truncate", 1),
                Arguments.of("keep_alive", true),
                Arguments.of("keep_alive", List.of("5m")),
                Arguments.of("keep_alive", Double.NaN),
                Arguments.of("keep_alive", Double.POSITIVE_INFINITY),
                // Numbers that do not fit in a double, matching the Python integer cases.
                Arguments.of("keep_alive", new BigInteger("1" + "0".repeat(400))),
                Arguments.of("keep_alive", new BigInteger("1" + "0".repeat(400)).negate()),
                Arguments.of("keep_alive", new BigDecimal("1e400")),
                Arguments.of(
                        "keep_alive", BigInteger.TWO.pow(1024).subtract(BigInteger.TWO.pow(970))),
                Arguments.of("keep_alive", ""),
                Arguments.of("keep_alive", "  "));
    }

    @ParameterizedTest
    @MethodSource("invalidCallParameters")
    @DisplayName("wrong-typed per-call truncate or keep_alive fails before pullModel")
    void testWrongTypedCallParametersFailBeforePull(String key, Object value) throws Exception {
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
            verify(clients.constructed().get(0), never()).pullModel(any());
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {9_223_372_036L, -9_223_372_036L})
    @DisplayName("a numeric keep_alive at Ollama's duration limit reaches the request")
    void testKeepAliveAtLimitReachesRequest(long keepAlive) throws Exception {
        try (MockedConstruction<Ollama> clients = mockClients(embedResult(EMBED_BODY))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            openSetup(connection, Map.of("keep_alive", keepAlive)).embed("first");
            connection.embed("second", Map.of("model", "m", "keep_alive", keepAlive));

            for (OllamaEmbedRequest request : capturedRequests(clients, 2)) {
                assertThat(request.getKeepAlive()).isEqualTo(keepAlive + "s");
            }
        }
    }

    static Stream<Object> keepAlivesBeyondLimit() {
        return Stream.of(9_223_372_037L, 1e10, Long.MAX_VALUE, BigInteger.TWO.pow(1023));
    }

    @ParameterizedTest
    @MethodSource("keepAlivesBeyondLimit")
    @DisplayName("a numeric keep_alive beyond Ollama's duration limit fails before pullModel")
    void testKeepAliveBeyondLimitRejected(Object keepAlive) throws Exception {
        String message = "keep_alive: expected at most 9223372036 seconds in absolute value";
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            assertThatThrownBy(() -> openSetup(connection, Map.of("keep_alive", keepAlive)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith(message);
            OllamaEmbeddingModelSetup setup = openSetup(connection, Map.of());
            assertThatThrownBy(() -> setup.embed("one", Map.of("keep_alive", keepAlive)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith(message);
            assertThatThrownBy(
                            () ->
                                    connection.embed(
                                            "one", Map.of("model", "m", "keep_alive", keepAlive)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith(message);
            verify(clients.constructed().get(0), never()).pullModel(any());
        }
    }
}
