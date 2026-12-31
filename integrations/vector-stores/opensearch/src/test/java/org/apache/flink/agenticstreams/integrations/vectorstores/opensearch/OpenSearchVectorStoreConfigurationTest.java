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
package org.apache.flink.agenticstreams.integrations.vectorstores.opensearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.embedding.model.TestingEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Tests how initialization parameters are validated and how they reach OpenSearch requests. */
class OpenSearchVectorStoreConfigurationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((name, type) -> null);

    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final List<OpenSearchVectorStore> stores = new ArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::respond);
        server.start();
    }

    @AfterEach
    void closeStoresAndServer() throws Exception {
        for (var store : stores) {
            store.close();
        }
        server.stop(0);
    }

    /** Reports every index as missing so that writes also create it. */
    private void respond(HttpExchange exchange) throws IOException {
        try {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String method = exchange.getRequestMethod();
            requests.add(
                    new Request(
                            method,
                            exchange.getRequestURI().toString(),
                            exchange.getRequestHeaders().getFirst("Authorization"),
                            new String(body, StandardCharsets.UTF_8)));
            if ("HEAD".equals(method)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write(new byte[] {'{', '}'});
        } finally {
            exchange.close();
        }
    }

    @Test
    void yamlOptionsReachRequests() throws Exception {
        String yaml =
                String.join(
                        "\n",
                        "name: docs",
                        "type: java",
                        "clazz: opensearch",
                        "endpoint: " + url("/search//"),
                        "index: docs.v1",
                        "service_type: domain",
                        "auth: Basic",
                        "username: user",
                        "password: secret",
                        "vector_field: vec",
                        "content_field: body",
                        "dims: '5'",
                        "max_bulk_mb: '1'");
        DescriptorSpec spec =
                new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
        ResourceDescriptor descriptor = YamlLoader.buildDescriptor(spec, ResourceType.VECTOR_STORE);
        assertThat(descriptor.getClazz())
                .isEqualTo(OpenSearchVectorStoreConfiguration.RESOURCE_NAME);

        var store = open(descriptor);
        store.addEmbedding(List.of(document("text")), null, Map.of());

        assertThat(paths())
                .containsExactly(
                        "HEAD /search/docs.v1",
                        "PUT /search/docs.v1",
                        "POST /search/_bulk",
                        "POST /search/docs.v1/_refresh");
        String credentials =
                Base64.getEncoder().encodeToString("user:secret".getBytes(StandardCharsets.UTF_8));
        assertThat(requests)
                .extracting(request -> request.authorization)
                .containsOnly("Basic " + credentials);
        JsonNode properties = MAPPER.readTree(requests.get(1).body).at("/mappings/properties");
        assertThat(properties.at("/vec/dimension").asInt()).isEqualTo(5);
        assertThat(properties.has("body")).isTrue();
        assertThat(requests.get(2).body).contains("\"body\":\"text\"", "\"vec\":[");
    }

    @Test
    void defaultsApplyWhenOptionsAreOmitted() throws Exception {
        assertThat(
                        new OpenSearchVectorStoreConfiguration(
                                        Map.of("endpoint", url(""), "index", "docs"))
                                .get(OpenSearchVectorStoreConfiguration.MAX_BULK_MB))
                .isEqualTo(5);

        var store = store(basicAuth());
        store.addEmbedding(List.of(document("text")), null, Map.of());
        JsonNode properties = MAPPER.readTree(requests.get(1).body).at("/mappings/properties");
        assertThat(properties.at("/embedding/dimension").asInt()).isEqualTo(1024);
        assertThat(properties.has("content")).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        ", , us-east-1/aoss",
        "serverless, eu-west-1, eu-west-1/aoss",
        "SERVERLESS, eu-west-1, eu-west-1/aoss",
        "domain, eu-west-1, eu-west-1/es",
        "Domain, eu-west-1, eu-west-1/es"
    })
    void iamRequestsAreSignedForTheServiceAndRegion(String serviceType, String region, String scope)
            throws Exception {
        Map<String, Object> options = new HashMap<>();
        if (serviceType != null) {
            options.put("service_type", serviceType);
            options.put("region", region);
        }
        System.setProperty("aws.accessKeyId", "key");
        System.setProperty("aws.secretAccessKey", "secret");
        try {
            var store = store(options);
            store.get(null, null, null, 1, Map.of());
        } finally {
            System.clearProperty("aws.accessKeyId");
            System.clearProperty("aws.secretAccessKey");
        }
        assertThat(requests)
                .singleElement()
                .extracting(request -> request.authorization)
                .asString()
                .startsWith("AWS4-HMAC-SHA256")
                .contains("/" + scope + "/aws4_request");
    }

    @Test
    void theConfiguredIndexIsAlsoReachableByName() throws Exception {
        var store = store(basicAuth("index", "Docs.v1"));
        assertThat(store.getDefaultCollection()).isEqualTo("Docs.v1");
        store.get(null, null, null, 1, Map.of());
        store.get(null, store.getDefaultCollection(), null, 1, Map.of());
        assertThat(paths()).hasSize(2).containsOnly("POST /Docs.v1/_search");
    }

    @Test
    void usesExactCollectionNames() throws Exception {
        var store = store(basicAuth("index", "docs-v1"));
        store.get(null, "Other.v1", null, 1, Map.of());
        store.queryEmbedding(new float[] {1}, 1, "docs.v1", null, Map.of());
        store.delete(null, "docs.v1", null, Map.of());
        var docs = List.of(document("text"));
        store.addEmbedding(docs, "docs.v1", Map.of());
        store.updateEmbedding(docs, "docs.v1", Map.of());
        store.createCollectionIfNotExists("2026-docs", Map.of());
        store.deleteCollection("docs.v1");

        assertThat(paths())
                .contains(
                        "POST /Other.v1/_search",
                        "POST /docs.v1/_search",
                        "POST /docs.v1/_delete_by_query",
                        "PUT /2026-docs",
                        "DELETE /docs.v1");
        assertThat(requests)
                .filteredOn(request -> request.path.equals("/_bulk"))
                .extracting(request -> MAPPER.readTree(request.body).at("/index/_index").asText())
                .containsExactly("docs.v1", "docs.v1");
    }

    @Test
    void rejectsInvalidCollectionsBeforeSendingRequests() throws Exception {
        var store = store(basicAuth());
        assertThatNullPointerException()
                .isThrownBy(() -> store.createCollectionIfNotExists(null, Map.of()));
        assertThatNullPointerException().isThrownBy(() -> store.deleteCollection(null));
        assertThatIllegalArgumentException().isThrownBy(() -> store.deleteCollection("docs*"));
        assertThatIllegalArgumentException().isThrownBy(() -> store.deleteCollection("docs[1]"));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> store.queryEmbedding(new float[] {1}, 5, "", null, Map.of()));
        assertThat(requests).isEmpty();
    }

    @Test
    void bulkRequestsAreSplitByEncodedSize() throws Exception {
        // 200,000 characters, but 600,000 bytes in UTF-8.
        Document document = document("\u4e2d".repeat(200_000));
        var store = store(basicAuth("max_bulk_mb", 1));
        store.addEmbedding(List.of(document, document), null, Map.of());
        assertThat(paths()).filteredOn("POST /_bulk"::equals).hasSize(2);
    }

    @Test
    void aDocumentAboveTheBulkLimitIsSentAlone() throws Exception {
        var store = store(basicAuth("max_bulk_mb", 1));
        store.addEmbedding(List.of(document("a".repeat(1_100_000))), null, Map.of());
        assertThat(paths()).filteredOn("POST /_bulk"::equals).hasSize(1);
    }

    @Test
    void numericOptionsAcceptLong() throws Exception {
        Map<String, Object> options = basicAuth("dims", 3L);
        options.put("max_bulk_mb", 1L);
        var store = store(options);
        store.createCollectionIfNotExists("docs", Map.of());
        assertThat(
                        MAPPER.readTree(requests.get(1).body)
                                .at("/mappings/properties/embedding/dimension")
                                .asInt())
                .isEqualTo(3);
    }

    @Test
    void largeBulkLimitsDoNotOverflow() throws Exception {
        var store = store(basicAuth("max_bulk_mb", 2048));
        store.addEmbedding(List.of(document("a"), document("b")), null, Map.of());
        assertThat(paths()).filteredOn("POST /_bulk"::equals).hasSize(1);
    }

    @ParameterizedTest
    @MethodSource("neighborCounts")
    void queryLimitCapsSizeWithoutChangingK(Object value, int expectedK, int expectedSize)
            throws Exception {
        var store = store(basicAuth());
        store.queryEmbedding(
                new float[] {1}, 5, null, null, Map.of("k", value, "ef_search", value));
        JsonNode body = MAPPER.readTree(requests.get(0).body);
        assertThat(body.path("size").asInt()).isEqualTo(expectedSize);
        JsonNode knn = body.at("/query/knn/embedding");
        assertThat(knn.path("k").asInt()).isEqualTo(expectedK);
        assertThat(knn.at("/method_parameters/ef_search").asInt()).isEqualTo(expectedK);
    }

    private static Stream<Arguments> neighborCounts() {
        return Stream.of(
                arguments(2, 2, 2),
                arguments(2L, 2, 2),
                arguments("2", 2, 2),
                arguments(100, 100, 5));
    }

    @ParameterizedTest
    @CsvSource({"0, 5", "-1, 5", "5, 0", "5, -1"})
    void queryRejectsNonPositiveCounts(int limit, int k) throws Exception {
        var store = store(basicAuth());
        var args = Map.<String, Object>of("k", k);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> store.queryEmbedding(new float[] {1}, limit, null, null, args));
        assertThat(requests).isEmpty();
    }

    @Test
    void nullQueryArgumentsAreTreatedAsOmitted() throws Exception {
        Map<String, Object> args = new HashMap<>();
        args.put("k", null);
        args.put("ef_search", null);
        args.put("min_score", null);
        var store = store(basicAuth());
        store.queryEmbedding(new float[] {1}, 5, null, null, args);
        JsonNode body = MAPPER.readTree(requests.get(0).body);
        assertThat(body.path("size").asInt()).isEqualTo(5);
        JsonNode knn = body.at("/query/knn/embedding");
        assertThat(knn.path("k").asInt()).isEqualTo(5);
        assertThat(knn.has("min_score")).isFalse();
        assertThat(knn.has("method_parameters")).isFalse();

        Map<String, Object> kWithNullMinScore = new HashMap<>();
        kWithNullMinScore.put("k", 10);
        kWithNullMinScore.put("min_score", null);
        store.queryEmbedding(new float[] {1}, 5, null, null, kWithNullMinScore);
        JsonNode secondBody = MAPPER.readTree(requests.get(1).body);
        assertThat(secondBody.path("size").asInt()).isEqualTo(5);
        JsonNode secondKnn = secondBody.at("/query/knn/embedding");
        assertThat(secondKnn.path("k").asInt()).isEqualTo(10);
        assertThat(secondKnn.has("min_score")).isFalse();
    }

    @ParameterizedTest
    @MethodSource("validMinScores")
    void queryWithMinScoreOmitsKAndUsesLimitAsSize(Object rawMinScore, float expectedMinScore)
            throws Exception {
        Map<String, Object> args = new HashMap<>();
        args.put("k", null);
        args.put("min_score", rawMinScore);
        store(basicAuth()).queryEmbedding(new float[] {1}, 5, null, null, args);
        JsonNode body = MAPPER.readTree(requests.get(0).body);
        assertThat(body.path("size").asInt()).isEqualTo(5);
        JsonNode knn = body.at("/query/knn/embedding");
        assertThat(knn.has("k")).isFalse();
        assertThat(knn.path("min_score").floatValue()).isEqualTo(expectedMinScore);
    }

    private static Stream<Arguments> validMinScores() {
        return Stream.of(
                arguments(0.75f, 0.75f),
                arguments(0.75, 0.75f),
                arguments(1, 1.0f),
                arguments(1L, 1.0f),
                arguments("0.75", 0.75f),
                arguments(1.5, 1.5f));
    }

    @Test
    void queryWithMinScorePreservesEfSearchAndFilters() throws Exception {
        store(basicAuth())
                .queryEmbedding(
                        new float[] {1, 2},
                        3,
                        null,
                        Map.of("src", "web"),
                        Map.of(
                                "min_score",
                                0.8,
                                "ef_search",
                                64,
                                "filter_query",
                                "{\"term\":{\"tag\":\"v1\"}}"));
        JsonNode body = MAPPER.readTree(requests.get(0).body);
        assertThat(body.path("size").asInt()).isEqualTo(3);
        JsonNode knn = body.at("/query/knn/embedding");
        assertThat(knn.has("k")).isFalse();
        assertThat(knn.path("min_score").floatValue()).isEqualTo(0.8f);
        assertThat(knn.at("/method_parameters/ef_search").asInt()).isEqualTo(64);
        assertThat(knn.at("/filter/bool/must")).hasSize(2);
    }

    @Test
    void queryRejectsCombiningKAndMinScore() throws Exception {
        var store = store(basicAuth());
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                store.queryEmbedding(
                                        new float[] {1},
                                        5,
                                        null,
                                        null,
                                        Map.of("k", 10, "min_score", 0.75)))
                .withMessageContaining("k")
                .withMessageContaining("min_score");
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                store.queryEmbedding(
                                        new float[] {1},
                                        5,
                                        null,
                                        null,
                                        Map.of("k", 0, "min_score", 0.75)))
                .withMessageContaining("k");
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                store.queryEmbedding(
                                        new float[] {1},
                                        5,
                                        null,
                                        null,
                                        Map.of("k", 5, "min_score", 0)))
                .withMessageContaining("min_score");
        assertThat(requests).isEmpty();
    }

    @Test
    void highLevelVectorStoreQueryWithMinScoreOmitsK() throws Exception {
        Map<String, Object> options = basicAuth("embedding_model", "emb");
        options.put("endpoint", url(""));
        options.put("index", "docs");
        var builder =
                ResourceDescriptor.Builder.newBuilder(
                        OpenSearchVectorStoreConfiguration.RESOURCE_NAME);
        options.forEach(builder::addInitialArgument);
        ResourceContext ctx =
                TestResourceContexts.fromGetResource(
                        (name, type) ->
                                new TestingEmbeddingModelSetup(
                                        Map.of("find similar", new float[] {0.25f, 0.75f})));
        var store = new OpenSearchVectorStore(builder.build(), ctx);
        stores.add(store);
        store.open();

        store.query(new VectorStoreQuery("find similar", 4, null, Map.of("min_score", 0.85)));

        JsonNode body = MAPPER.readTree(requests.get(0).body);
        assertThat(body.path("size").asInt()).isEqualTo(4);
        JsonNode knn = body.at("/query/knn/embedding");
        assertThat(knn.has("k")).isFalse();
        assertThat(knn.path("min_score").floatValue()).isEqualTo(0.85f);
    }

    @ParameterizedTest
    @MethodSource("invalidMinScores")
    void queryRejectsInvalidMinScore(Object value) throws Exception {
        var store = store(basicAuth());
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                store.queryEmbedding(
                                        new float[] {1}, 5, null, null, Map.of("min_score", value)))
                .withMessageContaining("min_score")
                .withMessageNotContaining("secret-value");
        assertThat(requests).isEmpty();
    }

    private static Stream<Arguments> invalidMinScores() {
        return Stream.of(
                arguments(0),
                arguments(0.0),
                arguments(-0.0f),
                arguments(-0.5),
                arguments(1e-50),
                arguments(1e40),
                arguments(Float.NaN),
                arguments(Double.NaN),
                arguments(Double.POSITIVE_INFINITY),
                arguments(Double.NEGATIVE_INFINITY),
                arguments("NaN"),
                arguments("Infinity"),
                arguments("secret-value"),
                arguments(true));
    }

    @ParameterizedTest
    @MethodSource("inexactIntegers")
    void queryRejectsValuesThatDoNotFitAnInt(String argument, Number value) throws Exception {
        var store = store(basicAuth());
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                store.queryEmbedding(
                                        new float[] {1}, 5, null, null, Map.of(argument, value)))
                .withMessageContaining(argument);
        assertThat(requests).isEmpty();
    }

    private static Stream<Arguments> inexactIntegers() {
        return Stream.of(
                arguments("k", 2.9),
                arguments("k", 4294967298L),
                arguments("ef_search", 2.9),
                arguments("ef_search", 4294967298L));
    }

    @ParameterizedTest
    @MethodSource("invalidOptions")
    void rejectsInvalidOptions(String key, Object value) {
        Map<String, Object> options = basicAuth(key, value);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> store(options))
                .withMessageContaining(key)
                .withMessageNotContaining("hunter2");
    }

    private static Stream<Arguments> invalidOptions() {
        return Stream.of(
                arguments("vector_feild", "vec"),
                arguments("endpoint", null),
                arguments("endpoint", " "),
                arguments("endpoint", "search.example.com"),
                arguments("endpoint", "ftp://search.example.com"),
                arguments("endpoint", "https://user:hunter2@search.example.com"),
                arguments("endpoint", "https://user:hunter2@[search"),
                arguments("endpoint", "https://search.example.com?token=hunter2"),
                arguments("index", null),
                arguments("index", ""),
                arguments("index", ".."),
                arguments("index", "do\tcs"),
                arguments("index", "docs%2A"),
                arguments("index", "docs[1]"),
                arguments("index", "docs{v1}"),
                arguments("index", "docs/_search?q="),
                arguments("index", "docs,other"),
                arguments("index", "_all"),
                arguments("service_type", "serverles"),
                arguments("auth", "iamm"),
                arguments("username", " "),
                arguments("password", ""),
                arguments("region", ""),
                arguments("vector_field", "content"),
                arguments("content_field", "metadata"),
                arguments("dims", 0),
                arguments("max_bulk_mb", 0));
    }

    @Test
    void requiresIndex() {
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                new OpenSearchVectorStoreConfiguration(
                                        Map.of("endpoint", "https://search.example.com")))
                .withMessageContaining("index");
    }

    @ParameterizedTest
    @MethodSource("conflictingAuthentication")
    void rejectsConflictingAuthentication(Map<String, Object> options, String message) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> store(options))
                .withMessageContaining(message);
    }

    private static Stream<Arguments> conflictingAuthentication() {
        return Stream.of(
                arguments(
                        Map.of("service_type", "domain", "auth", "basic", "username", "user"),
                        "requires username and password"),
                arguments(
                        Map.of("service_type", "domain", "auth", "basic", "password", "secret"),
                        "requires username and password"),
                arguments(
                        Map.of("auth", "basic", "username", "user", "password", "secret"),
                        "requires service_type: domain"),
                arguments(Map.of("username", "user"), "require auth: basic"),
                arguments(Map.of("password", "secret"), "require auth: basic"));
    }

    private OpenSearchVectorStore store(Map<String, Object> options) throws Exception {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("endpoint", url(""));
        arguments.put("index", "docs");
        arguments.putAll(options);
        var builder =
                ResourceDescriptor.Builder.newBuilder(
                        OpenSearchVectorStoreConfiguration.RESOURCE_NAME);
        arguments.forEach(builder::addInitialArgument);
        return open(builder.build());
    }

    private OpenSearchVectorStore open(ResourceDescriptor descriptor) throws Exception {
        var store = new OpenSearchVectorStore(descriptor, NOOP);
        stores.add(store);
        store.open();
        return store;
    }

    private static Map<String, Object> basicAuth(String key, Object value) {
        Map<String, Object> options = basicAuth();
        options.put(key, value);
        return options;
    }

    private static Map<String, Object> basicAuth() {
        Map<String, Object> options = new HashMap<>();
        options.put("service_type", "domain");
        options.put("auth", "basic");
        options.put("username", "user");
        options.put("password", "secret");
        return options;
    }

    private static Document document(String content) {
        return new Document(content, Map.of(), "id", new float[] {1}, null);
    }

    private String url(String path) {
        return "http://localhost:" + server.getAddress().getPort() + path;
    }

    private List<String> paths() {
        return requests.stream()
                .map(request -> request.method + " " + request.path)
                .collect(Collectors.toList());
    }

    private static final class Request {
        private final String method;
        private final String path;
        private final String authorization;
        private final String body;

        private Request(String method, String path, String authorization, String body) {
            this.method = method;
            this.path = path;
            this.authorization = authorization;
            this.body = body;
        }
    }
}
