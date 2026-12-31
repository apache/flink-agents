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
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests for {@link ElasticsearchVectorStore#get} when retrieving documents by IDs. */
class ElasticsearchVectorStoreGetByIdsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ElasticsearchVectorStore store(String endpoint, Map<String, Object> extraArgs) {
        Map<String, Object> args = new HashMap<>();
        args.put("hosts", endpoint);
        args.put("index", "articles");
        args.putAll(extraArgs);
        return new ElasticsearchVectorStore(
                new ResourceDescriptor(ElasticsearchVectorStore.class.getName(), args),
                TestResourceContexts.fromGetResource((name, type) -> null));
    }

    private static HttpServer startMgetServer(
            String responseJson,
            AtomicReference<String> requestPath,
            AtomicReference<JsonNode> requestBody)
            throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    requestPath.set(exchange.getRequestURI().getPath());
                    requestBody.set(MAPPER.readTree(exchange.getRequestBody()));
                    byte[] bytes = responseJson.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.getResponseHeaders().set("X-Elastic-Product", "Elasticsearch");
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(bytes);
                    }
                });
        server.start();
        return server;
    }

    @Test
    void omitsMissingDocumentsWhenAllIdsNotFound() throws Exception {
        var path = new AtomicReference<String>();
        var body = new AtomicReference<JsonNode>();
        String responseJson =
                "{\"docs\":["
                        + "{\"_index\":\"articles\",\"_id\":\"missing-1\",\"found\":false},"
                        + "{\"_index\":\"articles\",\"_id\":\"missing-2\",\"found\":false}"
                        + "]}";
        HttpServer server = startMgetServer(responseJson, path, body);
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            ElasticsearchVectorStore store = store(endpoint, Map.of());
            try {
                List<Document> docs = store.getByIds(List.of("missing-1", "missing-2"));
                assertThat(path.get()).isEqualTo("/articles/_mget");
                assertThat(body.get().path("ids"))
                        .extracting(JsonNode::asText)
                        .containsExactly("missing-1", "missing-2");
                assertThat(docs).isEmpty();
            } finally {
                store.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsOnlyFoundDocumentsInMixedBatch() throws Exception {
        var path = new AtomicReference<String>();
        var body = new AtomicReference<JsonNode>();
        String responseJson =
                "{\"docs\":["
                        + "{\"_index\":\"articles\",\"_id\":\"doc1\",\"found\":true,"
                        + "\"_source\":{\"_content\":\"hello\",\"_metadata\":{\"source\":\"a\"},"
                        + "\"_vector\":[0.1,0.2]}},"
                        + "{\"_index\":\"articles\",\"_id\":\"missing\",\"found\":false},"
                        + "{\"_index\":\"articles\",\"_id\":\"doc2\",\"found\":true,"
                        + "\"_source\":{\"_content\":\"world\",\"_metadata\":{\"source\":\"b\"}}}"
                        + "]}";
        HttpServer server = startMgetServer(responseJson, path, body);
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            ElasticsearchVectorStore store = store(endpoint, Map.of());
            try {
                List<Document> docs = store.getByIds(List.of("doc1", "missing", "doc2"));
                assertThat(path.get()).isEqualTo("/articles/_mget");
                assertThat(docs)
                        .containsExactly(
                                new Document("hello", Map.of("source", "a"), "doc1"),
                                new Document("world", Map.of("source", "b"), "doc2"));
                assertThat(docs).allSatisfy(doc -> assertThat(doc.getScore()).isNull());
            } finally {
                store.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void omitsMissingDocumentsWhenStoreInContentFieldIsFalse() throws Exception {
        var path = new AtomicReference<String>();
        var body = new AtomicReference<JsonNode>();
        String responseJson =
                "{\"docs\":["
                        + "{\"_index\":\"articles\",\"_id\":\"missing\",\"found\":false},"
                        + "{\"_index\":\"articles\",\"_id\":\"doc1\",\"found\":true,"
                        + "\"_source\":{\"title\":\"t1\",\"vec\":[1.0,2.0],"
                        + "\"_metadata\":{\"k\":\"v\"}}}"
                        + "]}";
        HttpServer server = startMgetServer(responseJson, path, body);
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            ElasticsearchVectorStore store =
                    store(endpoint, Map.of("store_in_content_field", false, "vector_field", "vec"));
            try {
                List<Document> docs = store.getByIds(List.of("missing", "doc1"));
                assertThat(docs)
                        .containsExactly(
                                new Document("{\"title\":\"t1\"}", Map.of("k", "v"), "doc1"));
            } finally {
                store.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void throwsWhenMgetReturnsItemFailures() throws Exception {
        var path = new AtomicReference<String>();
        var body = new AtomicReference<JsonNode>();
        String responseJson =
                "{\"docs\":["
                        + "{\"_index\":\"articles\",\"_id\":\"doc1\",\"found\":true,"
                        + "\"_source\":{\"_content\":\"ok\"}},"
                        + "{\"_index\":\"articles\",\"_id\":\"doc2\",\"error\":{"
                        + "\"type\":\"routing_missing_exception\","
                        + "\"reason\":\"routing is required for [articles]/[doc2]\"}},"
                        + "{\"_index\":\"articles\",\"_id\":\"doc3\",\"error\":{"
                        + "\"type\":\"shard_unavailable_exception\"}}"
                        + "]}";
        HttpServer server = startMgetServer(responseJson, path, body);
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            ElasticsearchVectorStore store = store(endpoint, Map.of());
            try {
                assertThatThrownBy(() -> store.getByIds(List.of("doc1", "doc2", "doc3")))
                        .isInstanceOf(RuntimeException.class)
                        .hasMessageContaining("doc2")
                        .hasMessageContaining("routing is required for [articles]/[doc2]")
                        .hasMessageContaining("doc3")
                        .hasMessageContaining("shard_unavailable_exception");
            } finally {
                store.close();
            }
        } finally {
            server.stop(0);
        }
    }
}
