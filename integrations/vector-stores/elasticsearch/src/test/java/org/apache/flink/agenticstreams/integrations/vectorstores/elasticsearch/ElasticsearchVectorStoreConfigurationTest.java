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

package org.apache.flink.agenticstreams.integrations.vectorstores.elasticsearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ElasticsearchVectorStoreConfigurationTest {
    private static ElasticsearchVectorStore store(Map<String, Object> args) {
        return new ElasticsearchVectorStore(
                new ResourceDescriptor(ElasticsearchVectorStore.class.getName(), args),
                TestResourceContexts.fromGetResource((name, type) -> null));
    }

    @Test
    void resolvesDefaultsAndParsesDescriptorValues() {
        var defaults = new ElasticsearchVectorStoreConfiguration(Map.of());
        assertThat(defaults.httpHosts()[0].toURI()).isEqualTo("http://localhost:9200");
        assertThat(defaults.get(ElasticsearchVectorStoreConfiguration.DIMS)).isEqualTo(768);
        assertThat(defaults.get(ElasticsearchVectorStoreConfiguration.STORE_IN_CONTENT_FIELD))
                .isTrue();
        var config =
                new ElasticsearchVectorStoreConfiguration(
                        Map.of(
                                "hosts",
                                "example.com:9200, https://example.org:9243/",
                                "dims",
                                "1536",
                                "store_in_content_field",
                                "false",
                                "api_key_base64",
                                "aWQ6a2V5"));
        assertThat(config.httpHosts())
                .extracting(host -> host.toURI())
                .containsExactly("http://example.com:9200", "https://example.org:9243");
        assertThat(config.get(ElasticsearchVectorStoreConfiguration.DIMS)).isEqualTo(1536);
        assertThat(config.get(ElasticsearchVectorStoreConfiguration.STORE_IN_CONTENT_FIELD))
                .isFalse();
    }

    @Test
    void acceptsServiceAliasesWithUnderscores() {
        var single =
                new ElasticsearchVectorStoreConfiguration(Map.of("host", "http://es_local:9200"));
        assertThat(single.httpHosts()[0].toURI()).isEqualTo("http://es_local:9200");
        var cluster =
                new ElasticsearchVectorStoreConfiguration(
                        Map.of("hosts", "es_local:9200, https://es_backup:9243/"));
        assertThat(cluster.httpHosts())
                .extracting(host -> host.toURI())
                .containsExactly("http://es_local:9200", "https://es_backup:9243");
    }

    @Test
    void exposesOnlyOverridableSearchDefaults() throws Exception {
        var store =
                store(
                        Map.of(
                                "index",
                                "docs",
                                "dims",
                                12,
                                "vector_field",
                                "values",
                                "k",
                                5,
                                "num_candidates",
                                10,
                                "filter_query",
                                "{\"match_all\":{}}"));
        try {
            assertThat(store.getStoreKwargs())
                    .containsExactlyInAnyOrderEntriesOf(
                            Map.of(
                                    "k",
                                    5,
                                    "num_candidates",
                                    10,
                                    "filter_query",
                                    "{\"match_all\":{}}"));
        } finally {
            store.close();
        }
    }

    static Stream<Map<String, Object>> invalidOptions() {
        return Stream.of(
                Map.of("host", "localhost:9200", "hosts", "localhost:9201"),
                Map.of("host", "ftp://localhost:9200"),
                Map.of("host", "http://private-value@es_local:9200"),
                Map.of("hosts", "es_local:9200, es_backup:70000"),
                Map.of("host", "es_local:invalid"),
                Map.of("host", "http://es_local:9200/path"),
                Map.of("host", "https://private-value@localhost:9200"),
                Map.of("hosts", "localhost:9200,"),
                Map.of("host", "localhost:70000"),
                Map.of("host", "http://localhost:9200/path"),
                Map.of("username", "private-value"),
                Map.of("password", "private-value"),
                Map.of("api_key_base64", "private-value"),
                Map.of("api_key_id", "private-value"),
                Map.of("api_key_secret", "private-value"),
                Map.of(
                        "api_key_base64",
                        "private-value",
                        "username",
                        "user",
                        "password",
                        "private-value"),
                Map.of(
                        "api_key_id",
                        "id",
                        "api_key_secret",
                        "private-value",
                        "api_key_base64",
                        "private-value"),
                Map.of("index", " "),
                Map.of("index", "*"),
                Map.of("index", "docs%2Fother"),
                Map.of("k", 8, "num_candidates", 7),
                Map.of("index", "one,two"),
                Map.of("vector_field", "_content"),
                Map.of("metadata_field", " "),
                Map.of("dims", 0),
                Map.of("dims", 1.5),
                Map.of("k", 0),
                Map.of("num_candidates", 10001),
                Map.of("filter_query", " "),
                Map.of("store_in_content_field", "yes"),
                Map.of("unknown", "private-value"));
    }

    @ParameterizedTest
    @MethodSource("invalidOptions")
    void rejectsInvalidOptionsWithoutEchoingValues(Map<String, Object> args) {
        assertThatThrownBy(() -> store(args).close())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("private-value")
                .hasNoCause();
    }

    @Test
    void validatesTheEffectiveQueryBeforeSending() throws Exception {
        var store = store(Map.of("index", "articles", "k", 4, "num_candidates", 10));
        try {
            for (Map<String, Object> args :
                    List.<Map<String, Object>>of(
                            Map.of("k", 11),
                            Map.of("num_candidates", 3),
                            Map.of("k", 0),
                            Map.of("k", 1.5),
                            Map.of("num_candidates", 10001),
                            Map.of("filter_query", 123))) {
                assertThatThrownBy(() -> store.queryEmbedding(new float[] {1}, 3, null, null, args))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> store.queryEmbedding(new float[] {1}, 3, " ", null, Map.of()))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            store.close();
        }
    }

    @Test
    void directQueriesInheritDefaultsAndIsolateOverrides() throws Exception {
        var request = new AtomicReference<JsonNode>();
        var path = new AtomicReference<String>();
        var auth = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var mapper = new ObjectMapper();
        server.createContext(
                "/",
                exchange -> {
                    request.set(mapper.readTree(exchange.getRequestBody()));
                    path.set(exchange.getRequestURI().getPath());
                    auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    byte[] bytes =
                            ("{\"took\":1,\"timed_out\":false,\"_shards\":{\"total\":1,\"successful\":1,\"failed\":0},"
                                            + "\"hits\":{\"hits\":[]}}")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.getResponseHeaders().set("X-Elastic-Product", "Elasticsearch");
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(bytes);
                    }
                });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            var store =
                    store(
                            Map.of(
                                    "hosts",
                                    endpoint,
                                    "index",
                                    "articles",
                                    "vector_field",
                                    "values",
                                    "k",
                                    7,
                                    "num_candidates",
                                    20,
                                    "filter_query",
                                    "{\"term\":{\"status\":\"published\"}}",
                                    "api_key_id",
                                    "id",
                                    "api_key_secret",
                                    "key"));
            try {
                float[] vector = {1, 2};
                store.queryEmbedding(vector, 3, null, null, Map.of());
                assertThat(path.get()).isEqualTo("/articles/_search");
                assertThat(auth.get()).isEqualTo("ApiKey aWQ6a2V5");
                assertThat(request.get().path("size").asInt()).isEqualTo(3);
                assertThat(knn(request.get()).path("field").asText()).isEqualTo("values");
                assertThat(knn(request.get()).path("k").asInt()).isEqualTo(7);
                assertThat(knn(request.get()).path("num_candidates").asInt()).isEqualTo(20);
                assertThat(knn(request.get()).path("filter").toString()).contains("published");
                store.queryEmbedding(
                        vector,
                        10,
                        "docs.v1",
                        null,
                        Map.of(
                                "k",
                                "2",
                                "num_candidates",
                                5L,
                                "filter_query",
                                "{\"match_all\":{}}"));
                assertThat(path.get()).isEqualTo("/docs.v1/_search");
                assertThat(request.get().path("size").asInt()).isEqualTo(2);
                assertThat(knn(request.get()).path("num_candidates").asInt()).isEqualTo(5);
                assertThat(knn(request.get()).path("filter").toString())
                        .contains("match_all")
                        .doesNotContain("published");
                Map<String, Object> cleared = new HashMap<>();
                cleared.put("k", null);
                cleared.put("num_candidates", null);
                cleared.put("filter_query", null);
                store.queryEmbedding(vector, 6000, null, null, cleared);
                assertThat(knn(request.get()).path("k").asInt()).isEqualTo(6000);
                assertThat(knn(request.get()).path("num_candidates").asInt()).isEqualTo(10000);
                assertThat(knn(request.get()).has("filter")).isFalse();
                store.queryEmbedding(vector, 10, null, null, Map.of());
                assertThat(knn(request.get()).path("k").asInt()).isEqualTo(7);
                assertThat(knn(request.get()).path("filter").toString()).contains("published");
            } finally {
                store.close();
            }
        } finally {
            server.stop(0);
        }
    }

    private static JsonNode knn(JsonNode request) {
        JsonNode knn = request.path("knn");
        return knn.isArray() ? knn.path(0) : knn;
    }
}
