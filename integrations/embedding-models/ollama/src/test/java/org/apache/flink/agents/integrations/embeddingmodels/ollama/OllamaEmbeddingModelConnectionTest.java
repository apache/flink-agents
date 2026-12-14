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
import org.apache.flink.agents.api.annotation.EmbeddingModelConnection;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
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
import org.mockito.MockedConstruction;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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

    /** A local server that answers /api/embed with queued bodies and records requests. */
    private static final class FakeOllamaServer implements AutoCloseable {
        private final HttpServer server;
        private final Deque<String> responses = new ArrayDeque<>();
        private final List<JsonNode> requests = new ArrayList<>();
        private volatile int status = 200;
        private volatile long delayMillis = 0;

        FakeOllamaServer(String... bodies) throws IOException {
            responses.addAll(List.of(bodies));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/embed",
                    exchange -> {
                        synchronized (this) {
                            requests.add(JSON.readTree(exchange.getRequestBody()));
                        }
                        if (delayMillis > 0) {
                            try {
                                Thread.sleep(delayMillis);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        byte[] body = responses.pop().getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(status, body.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(body);
                        }
                    });
            server.start();
        }

        String host() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        synchronized List<JsonNode> requests() {
            return new ArrayList<>(requests);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static ResourceContext dummyResource =
            TestResourceContexts.fromGetResource((a, b) -> null);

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
    @DisplayName("Test EmbeddingModelSetup annotation presence on setup class")
    void testSetupAnnotationPresence() {
        class DummySetup extends BaseEmbeddingModelSetup {
            public DummySetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
                super(descriptor, resourceContext);
            }

            public Map<String, Object> getParameters() {
                Map<String, Object> parameters = new HashMap<>();
                if (model != null) {
                    parameters.put("model", model);
                }
                return parameters;
            }

            @Override
            public void open() {
                connection = new OllamaEmbeddingModelConnection(buildDescriptor(), dummyResource);
            }
        }
        DummySetup setup =
                new DummySetup(
                        new ResourceDescriptor(
                                DummySetup.class.getName(), Map.of("connection", "ollama")),
                        dummyResource);
        setup.open();
        assertNotNull(setup.getConnection());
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
        try (FakeOllamaServer server =
                        new FakeOllamaServer(
                                "{\"embeddings\":[[0.1,0.2]]" + usage + "}",
                                "{\"embeddings\":[[0.1,0.2],[0.3,0.4]]" + usage + "}");
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);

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
            assertEquals(2, server.requests().size());
        }
    }

    @Test
    void testSetupModelAndPerCallOverrideReachRequest() throws Exception {
        String body = "{\"embeddings\":[[0.1]]}";
        try (FakeOllamaServer server = new FakeOllamaServer(body, body, body, body);
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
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
            for (JsonNode request : server.requests()) {
                models.add(request.get("model").asText());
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

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("a blank host is rejected")
    void testConnectionRejectsBlankHost(String host) {
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        buildDescriptor(host), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("host: expected a non-blank URL");
    }

    @Test
    @DisplayName("a non-string host is rejected")
    void testConnectionRejectsNonStringHost() {
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        connectionDescriptor(Map.of("host", 11434)), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("host: expected a string");
    }

    @Test
    @DisplayName("a host that is not a URL is rejected naming host")
    void testConnectionRejectsMalformedHost() {
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        buildDescriptor("http://bad host"), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("host:");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "localhost:11434",
                "ftp://localhost:11434",
                "http://",
                "/api",
                " http://localhost:11434",
                "http://localhost:11434 ",
                "http://local host:11434",
                "http://localhost:11434?x=1",
                "http://localhost:11434#f"
            })
    @DisplayName("a host that is not an http(s) URL with a server is rejected naming host")
    void testConnectionRejectsNonHttpHost(String host) {
        assertThatThrownBy(
                        () ->
                                new OllamaEmbeddingModelConnection(
                                        buildDescriptor(host), dummyResource))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "host: expected a URL such as http://localhost:11434, got '" + host + "'");
    }

    @Test
    @DisplayName("the default 60 s timeout is set on the embed HTTP request")
    void testDefaultTimeoutOnEmbedHttpRequest() {
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor("https://ollama.example:8443/"), dummyResource);
            java.net.http.HttpRequest request = connection.newEmbedHttpRequest("{}");
            assertThat(request.timeout()).contains(Duration.ofSeconds(60));
            assertThat(request.uri().toString()).isEqualTo("https://ollama.example:8443/api/embed");
            assertThat(connection.httpClient().connectTimeout()).contains(Duration.ofSeconds(60));
            assertThat(connection.ollamaClient()).isSameAs(clients.constructed().get(0));
        }
    }

    @Test
    @DisplayName("the largest timeout, 86400 s, is accepted")
    void testMaximumTimeoutAccepted() {
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            connectionDescriptor(
                                    Map.of("host", "http://localhost:11434", "timeout", 86_400L)),
                            dummyResource);
            assertThat(connection.newEmbedHttpRequest("{}").timeout())
                    .contains(Duration.ofSeconds(86_400));
            verify(clients.constructed().get(0)).setRequestTimeoutSeconds(86_400L);
        }
    }

    @Test
    @DisplayName("host is contacted and timeout defaults to 60 s on the client")
    void testHostIsContactedAndDefaultTimeoutApplied() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer(EMBED_BODY, EMBED_BODY);
                MockedConstruction<Ollama> clients =
                        mockConstruction(
                                Ollama.class,
                                (mock, context) ->
                                        assertEquals(
                                                List.of(server.host() + "/"),
                                                context.arguments()))) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host() + "/"), dummyResource);
            connection.embed("first", Map.of("model", "m"));

            assertThat(server.requests()).hasSize(1);
            Ollama client = clients.constructed().get(0);
            verify(client).setRequestTimeoutSeconds(60L);
            verify(client).pullModel("m");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"long", "string"})
    @DisplayName("timeout reaches the Ollama client from longs and integral strings")
    void testConfiguredTimeoutApplied(String form) throws Exception {
        Object timeout = "long".equals(form) ? (Object) 7L : "7";
        try (MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            new OllamaEmbeddingModelConnection(
                    connectionDescriptor(
                            Map.of("host", "http://localhost:11434", "timeout", timeout)),
                    dummyResource);
            verify(clients.constructed().get(0)).setRequestTimeoutSeconds(7L);
        }
    }

    @Test
    @DisplayName("an embed request exceeding timeout fails with HttpTimeoutException")
    void testEmbedRequestTimeout() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer(EMBED_BODY);
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            server.delayMillis = 3_000;
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            connectionDescriptor(Map.of("host", server.host(), "timeout", 1)),
                            dummyResource);
            long start = System.nanoTime();
            assertThatThrownBy(() -> connection.embed("first", Map.of("model", "m")))
                    .isInstanceOf(RuntimeException.class)
                    .hasCauseInstanceOf(HttpTimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isLessThan(Duration.ofSeconds(3));
        }
    }

    @Test
    @DisplayName("A non-200 response fails with the status and body")
    void testNon200ResponseFails() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer("{\"error\":\"model not found\"}");
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            server.status = 500;
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
            assertThatThrownBy(() -> connection.embed("first", Map.of("model", "m")))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("500")
                    .hasMessageContaining("{\"error\":\"model not found\"}");
        }
    }

    @Test
    @DisplayName("Credentials in the host are masked in HTTP error messages")
    void testNon200ResponseMasksHostCredentials() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer("{\"error\":\"unauthorized\"}");
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            server.status = 401;
            String host = server.host().replace("http://", "http://user:s3cret@");
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(buildDescriptor(host), dummyResource);
            assertThatThrownBy(() -> connection.embed("first", Map.of("model", "m")))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("401")
                    .hasMessageContaining("http://***@127.0.0.1:")
                    .hasMessageNotContaining("s3cret");
        }
    }

    static Stream<Arguments> invalidConnectionArguments() {
        return Stream.of(
                Arguments.of("timeout", 0),
                Arguments.of("timeout", -5),
                Arguments.of("timeout", "abc"),
                Arguments.of("timeout", 1.5),
                Arguments.of("timeout", 3.0),
                Arguments.of("timeout", true),
                Arguments.of("timeout", null),
                Arguments.of("timeout", 86_401L),
                Arguments.of("timeout", Long.MAX_VALUE),
                Arguments.of("request_timeout", 10),
                Arguments.of("base_url", "http://localhost:11434"),
                Arguments.of("think", true));
    }

    @ParameterizedTest
    @MethodSource("invalidConnectionArguments")
    @DisplayName("invalid or unknown connection parameters fail naming the key")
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
                    .hasMessageContaining(key);
        }
    }

    @Test
    @DisplayName("defaults send truncate=true and no keep_alive or options")
    void testSetupDefaultsReachRequest() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer(EMBED_BODY);
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
            openSetup(connection, Map.of()).embed("first");

            JsonNode request = server.requests().get(0);
            assertThat(request.get("model").asText()).isEqualTo("nomic-embed-text");
            assertThat(request.get("truncate").asBoolean()).isTrue();
            assertThat(request.has("keep_alive")).isFalse();
            assertThat(request.has("options")).isFalse();
        }
    }

    @Test
    @DisplayName("setup truncate, keep_alive and additional_kwargs reach the request")
    void testSetupValuesReachRequest() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer(EMBED_BODY);
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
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

            JsonNode request = server.requests().get(0);
            assertThat(request.get("model").asText()).isEqualTo("all-minilm");
            assertThat(request.get("truncate").asBoolean()).isFalse();
            assertThat(request.get("keep_alive").asText()).isEqualTo("5m");
            assertThat(request.get("options").get("num_ctx").asInt()).isEqualTo(512);
            assertThat(request.get("options").get("seed").asInt()).isEqualTo(3);
            assertThat(request.get("options").size()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("numeric keep_alive is sent as a duration in seconds")
    void testNumericKeepAliveSentAsSeconds() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer(EMBED_BODY, EMBED_BODY, EMBED_BODY);
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
            OllamaEmbeddingModelSetup setup = openSetup(connection, Map.of("keep_alive", 300));
            setup.embed("first");
            setup.embed("second", Map.of("keep_alive", 1.5));
            connection.embed("third", Map.of("model", "m", "keep_alive", 60.0));

            List<JsonNode> requests = server.requests();
            assertThat(requests.get(0).get("keep_alive").asText()).isEqualTo("300s");
            assertThat(requests.get(1).get("keep_alive").asText()).isEqualTo("1.5s");
            assertThat(requests.get(2).get("keep_alive").asText()).isEqualTo("60s");
        }
    }

    @Test
    @DisplayName("additional_kwargs entries override named model, truncate and keep_alive")
    void testAdditionalKwargsOverrideReachRequest() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer(EMBED_BODY);
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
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

            JsonNode request = server.requests().get(0);
            assertThat(request.get("model").asText()).isEqualTo("extra");
            assertThat(request.get("truncate").asBoolean()).isFalse();
            assertThat(request.get("keep_alive").asText()).isEqualTo("120s");
            assertThat(request.get("options").size()).isEqualTo(1);
            assertThat(request.get("options").get("num_ctx").asInt()).isEqualTo(512);
        }
    }

    @Test
    @DisplayName("per-call parameters override setup values")
    void testPerCallOverridesReachRequest() throws Exception {
        try (FakeOllamaServer server = new FakeOllamaServer(EMBED_BODY);
                MockedConstruction<Ollama> clients = mockConstruction(Ollama.class)) {
            OllamaEmbeddingModelConnection connection =
                    new OllamaEmbeddingModelConnection(
                            buildDescriptor(server.host()), dummyResource);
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

            JsonNode request = server.requests().get(0);
            assertThat(request.get("model").asText()).isEqualTo("override");
            assertThat(request.get("truncate").asBoolean()).isFalse();
            assertThat(request.get("keep_alive").asText()).isEqualTo("-1m");
            JsonNode options = request.get("options");
            assertThat(options.get("num_ctx").asInt()).isEqualTo(1024);
            assertThat(options.get("seed").asInt()).isEqualTo(3);
            assertThat(options.get("temperature").asDouble()).isEqualTo(0.5);
            assertThat(options.has("truncate")).isFalse();
            assertThat(options.has("keep_alive")).isFalse();
            assertThat(options.has("model")).isFalse();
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
}
