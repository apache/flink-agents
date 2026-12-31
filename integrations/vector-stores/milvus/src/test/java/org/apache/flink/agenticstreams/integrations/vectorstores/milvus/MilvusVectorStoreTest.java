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

package org.apache.flink.agenticstreams.integrations.vectorstores.milvus;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.gson.JsonObject;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.ConsistencyLevel;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.common.IndexParam.MetricType;
import io.milvus.v2.exception.ErrorCode;
import io.milvus.v2.exception.MilvusClientException;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.DescribeCollectionReq;
import io.milvus.v2.service.collection.request.GetLoadStateReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.collection.request.ReleaseCollectionReq;
import io.milvus.v2.service.collection.response.DescribeCollectionResp;
import io.milvus.v2.service.index.request.DescribeIndexReq;
import io.milvus.v2.service.index.response.DescribeIndexResp;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.SearchResp;
import org.apache.flink.agenticstreams.api.embedding.model.TestingEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tests for {@link MilvusVectorStore}. */
public class MilvusVectorStoreTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private final ArgumentCaptor<CreateCollectionReq> create = ArgumentCaptor.captor();
    private final ArgumentCaptor<LoadCollectionReq> load = ArgumentCaptor.captor();
    private final ArgumentCaptor<QueryReq> read = ArgumentCaptor.captor();
    private final ArgumentCaptor<SearchReq> search = ArgumentCaptor.captor();
    private ConnectConfig connection;

    private MockedConstruction<MilvusClientV2> mockClient() {
        return mockClient(client -> {});
    }

    private MockedConstruction<MilvusClientV2> mockClient(Consumer<MilvusClientV2> setup) {
        return mockConstruction(
                MilvusClientV2.class,
                (client, context) -> {
                    connection = (ConnectConfig) context.arguments().get(0);
                    when(client.createSchema()).thenCallRealMethod();
                    when(client.query(any())).thenReturn(QueryResp.builder().build());
                    setup.accept(client);
                });
    }

    @Test
    void defaultsReachMilvusWithoutAnEmbeddingModel() throws Exception {
        try (var clients = mockClient()) {
            var store = store(null);
            store.open();
            assertThat(clients.constructed()).isEmpty();
            assertThat(store.getDefaultCollection()).isEqualTo("flink_agents_milvus_collection");
            assertThat(store.getStoreKwargs()).isEmpty();
            assertThatThrownBy(() -> store.query(new VectorStoreQuery("text", 1)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("No embedding model");

            store.createCollectionIfNotExists("docs", Map.of());
            store.get(null, null, null, null, Map.of());
            assertThat(connection.getUri()).isEqualTo("http://localhost:19530");
            assertThat(connection.isSecure()).isFalse();
            assertThat(connection.isEnablePrecheck()).isFalse();
            assertThat(connection.getAuthorization()).isNull();
            assertThat(connection.getDbName()).isNull();

            var client = clients.constructed().get(0);
            verify(client).createCollection(create.capture());
            var request = create.getValue();
            var schema = request.getCollectionSchema();
            assertThat(schema.getField("embedding").getDimension()).isEqualTo(768);
            assertThat(schema.getField("id").getMaxLength()).isEqualTo(65535);
            assertThat(schema.getField("content").getMaxLength()).isEqualTo(65535);
            assertThat(request.getNumShards()).isOne();
            assertThat(request.getConsistencyLevel()).isEqualTo(ConsistencyLevel.BOUNDED);
            IndexParam vector = request.getIndexParams().get(0);
            assertThat(vector.getMetricType()).isEqualTo(MetricType.COSINE);
            assertThat(vector.getIndexType()).isEqualTo(IndexParam.IndexType.AUTOINDEX);
            assertThat(vector.getExtraParams()).isEmpty();
            verify(client).loadCollection(load.capture());
            assertThat(load.getValue().getTimeout()).isEqualTo(120000L);
            verify(client).query(read.capture());
            assertThat(read.getValue().getCollectionName()).isEqualTo(store.getDefaultCollection());
            assertThat(read.getValue().getLimit()).isEqualTo(10000L);
            store.close();
        }
    }

    @Test
    void yamlOptionsReachTheClient() throws Exception {
        try (var clients = mockClient()) {
            var store = yamlStore(NOOP);
            String user = "Alice \"A\"\\team\n";
            store.get(null, null, Map.of("user name", user), null, Map.of());
            assertThat(connection.getUri()).isEqualTo("https://example.com:443/catalog");
            assertThat(connection.isSecure()).isTrue();
            assertThat(connection.getAuthorization()).isEqualTo("test-token");
            assertThat(connection.getDbName()).isEqualTo("catalog");
            assertThat(store.getStoreKwargs())
                    .containsOnly(entry("search_params", Map.of("nprobe", 4)));

            verify(clients.constructed().get(0)).query(read.capture());
            var request = read.getValue();
            assertThat(request.getCollectionName()).isEqualTo("articles");
            assertThat(request.getDatabaseName()).isEqualTo("catalog");
            assertThat(request.getLimit()).isEqualTo(10000L);
            assertThat(request.getConsistencyLevel()).isEqualTo(ConsistencyLevel.STRONG);
            assertThat(request.getFilter())
                    .startsWith("attrs[\"user name\"] == {")
                    .doesNotContain("Alice");
            assertThat(request.getFilterTemplateValues().values()).containsExactly(user);
            store.close();
        }
    }

    private static MilvusVectorStore yamlStore(ResourceContext context) throws IOException {
        var yaml = MilvusVectorStoreTest.class.getResource("/milvus-store.yaml");
        var spec = new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
        var descriptor = YamlLoader.buildDescriptor(spec, ResourceType.VECTOR_STORE);
        assertThat(descriptor.getClazz()).isEqualTo(MilvusVectorStoreConfiguration.RESOURCE_NAME);
        return new MilvusVectorStore(descriptor, context);
    }

    @Test
    void collectionOverridesStayLocal() throws Exception {
        try (var clients = mockClient()) {
            var store = yamlStore(NOOP);
            store.createCollectionIfNotExists(
                    "other",
                    Map.ofEntries(
                            entry("metric_type", "l2"),
                            entry("dims", 32),
                            entry("num_shards", 2),
                            entry("index_params", Map.of("nlist", 8)),
                            entry(
                                    "metadata_index_cast_types",
                                    Map.of("rank", "VARCHAR", "active", "BOOL")),
                            entry("metadata", Map.of())));
            store.createCollectionIfNotExists("articles", Map.of());

            var client = clients.constructed().get(0);
            verify(client, times(2)).createCollection(create.capture());
            var other = create.getAllValues().get(0);
            var index = other.getIndexParams().get(0);
            assertThat(index.getMetricType()).isEqualTo(MetricType.L2);
            assertThat(index.getExtraParams()).isEqualTo(Map.of("nlist", 8));
            assertThat(other.getNumShards()).isEqualTo(2);
            assertThat(other.getCollectionSchema().getField("vec").getDimension()).isEqualTo(32);
            assertMetadataCast(other, "attrs[\"rank\"]", "VARCHAR");
            assertMetadataCast(other, "attrs[\"active\"]", "BOOL");
            assertMetadataCast(other, "attrs[\"source\"]", "VARCHAR");

            var request = create.getValue();
            assertThat(request.getDatabaseName()).isEqualTo("catalog");
            assertThat(request.getConsistencyLevel()).isEqualTo(ConsistencyLevel.STRONG);
            assertThat(request.getNumShards()).isEqualTo(3);
            var schema = request.getCollectionSchema();
            assertThat(schema.getField("vec").getDimension()).isEqualTo(5);
            assertThat(schema.getField("uid").getMaxLength()).isEqualTo(65535);
            assertThat(schema.getField("body").getMaxLength()).isEqualTo(65535);
            IndexParam vector = request.getIndexParams().get(0);
            assertThat(vector.getFieldName()).isEqualTo("vec");
            assertThat(vector.getIndexType()).isEqualTo(IndexParam.IndexType.IVF_FLAT);
            assertThat(vector.getMetricType()).isEqualTo(MetricType.IP);
            assertThat(vector.getExtraParams()).containsEntry("nlist", 16);
            assertMetadataCast(request, "attrs[\"rank\"]", "DOUBLE");
            assertThat(request.getIndexParams())
                    .extracting(IndexParam::getIndexName)
                    .doesNotContain("attrs_active_json_index");
            assertMetadataCast(request, "attrs[\"source\"]", "VARCHAR");
            store.close();
        }
    }

    private static void assertMetadataCast(CreateCollectionReq request, String path, String type) {
        assertThat(request.getIndexParams())
                .extracting(IndexParam::getExtraParams)
                .contains(Map.of("json_path", path, "json_cast_type", type));
    }

    @Test
    void passesIpv6UriAndPasswordToClient() throws Exception {
        try (var clients = mockClient()) {
            var store =
                    store(
                            Map.ofEntries(
                                    entry("uri", "http://[::1]:19531/test_db"),
                                    entry("username", "user"),
                                    entry("password", "secret")));
            store.get(null, null, null, null, Map.of());
            assertThat(clients.constructed()).hasSize(1);
            assertThat(connection.getUri()).isEqualTo("http://[::1]:19531/test_db");
            assertThat(connection.getPort()).isEqualTo(19531);
            assertThat(connection.getDbName()).isEqualTo("test_db");
            assertThat(connection.getUsername()).isEqualTo("user");
            assertThat(connection.getAuthorization()).isEqualTo("user:secret");
            assertThat(store.getStoreKwargs()).doesNotContainKeys("username", "password");
            store.close();
        }
    }

    @ParameterizedTest
    @CsvSource({
        "unknown, 1",
        "collection_name, docs",
        "index, docs",
        "host, localhost",
        "port, 19530",
        "enable_precheck, true",
        "id_max_length, 64",
        "content_max_length, 1024",
        "max_get_limit, 25",
        "search_params, wrong",
        "dims, 1",
        "dims, 2147483648",
        "num_shards, 0",
        "load_timeout_ms, 15000",
        "metric_type, HAMMING",
        "index_type, BIN_FLAT",
        "index_type, ivf-flat",
        "consistency_level, unknown",
        "index_params, wrong",
        "metadata_index_cast_types, wrong",
        "uri, localhost",
        "uri, http://localhost:65536",
        "uri, ftp://localhost:19530",
        "uri, http://localhost:19530/catalog?other_db",
        "uri, http://localhost:19530/catalog#other_db",
        "uri, http://user:pw@localhost:19530",
        "uri, http://localhost:0",
        "uri, http://localhost:wrong",
        "uri, https://example.com/db/extra",
        "uri, http://localhost:19530/bad-name",
        "db_name, catalog",
        "uri, ''",
        "embedding_model, ''",
        "embedding_model, '  '",
        "id_field, content",
        "vector_field, bad-key",
        "collection, ''",
        "username, user",
        "password, secret"
    })
    @MethodSource("invalidOptionValues")
    void rejectsInvalidArguments(String key, Object value) {
        Map<String, Object> args = Collections.singletonMap(key, value);
        assertThatThrownBy(() -> store(args))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    private static Stream<Arguments> invalidOptionValues() {
        return Stream.of(
                arguments("embedding_model", 42),
                arguments("dims", null),
                arguments("dims", 3.5),
                arguments("collection", true),
                arguments("uri", false),
                arguments("search_params", null),
                arguments("search_params", Map.of("topk", 7)),
                arguments("search_params", Map.of("anns_field", "other")),
                arguments("search_params", Map.of("params", Map.of("ef", 5))),
                arguments("search_params", Collections.singletonMap("nprobe", null)),
                arguments("index_params", Map.of(" ", 5)),
                arguments("index_params", Collections.singletonMap("nlist", null)),
                arguments("search_params", Map.of("metric_type", "IP")),
                arguments("search_params", Map.of(1, 2)),
                arguments("search_params", Map.of(" ", 2)),
                arguments("token", 42),
                arguments("index_params", Map.of("metric_type", "L2")),
                arguments("index_params", Map.of("index_type", "FLAT")),
                arguments("metadata_index_keys", List.of("source")),
                arguments("metadata_index_cast_types", Map.of("bad-key", "VARCHAR")),
                arguments("metadata_index_cast_types", Map.of(" rank ", "DOUBLE")),
                arguments("metadata_index_cast_types", Map.of(1, "DOUBLE")),
                arguments("metadata_index_cast_types", Collections.singletonMap("score", null)),
                arguments("metadata_index_cast_types", Map.of("score", "unknown")));
    }

    @Test
    void rejectsConflictingCredentials() {
        var credentials =
                Map.<String, Object>of("username", "user", "password", "secret", "token", "other");
        assertThatThrownBy(() -> store(credentials))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("token");
    }

    @Test
    void rejectsInvalidCallsBeforeOpeningClient() {
        try (var clients = mockClient()) {
            var store = store(Map.of());
            var filters = Map.<String, Object>of("user_id", List.of("alice"));
            assertThatThrownBy(() -> store.delete(null, null, filters, Map.of()))
                    .isInstanceOf(UnsupportedOperationException.class);
            for (Object params :
                    List.of(
                            "metric_type=IP",
                            List.of("IP"),
                            Map.of(1, 2),
                            Map.of(" ", 1),
                            Map.of("topk", 20),
                            Map.of("anns_field", "other"),
                            Map.of("params", Map.of("nprobe", 8)))) {
                var args = Map.<String, Object>of("search_params", params);
                assertThatThrownBy(() -> firstHit(store, args))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("search_params");
            }
            assertThat(clients.constructed()).isEmpty();
        }
    }

    private static MilvusVectorStore store(Map<String, Object> arguments) {
        return new MilvusVectorStore(
                new ResourceDescriptor(MilvusVectorStore.class.getName(), arguments), NOOP);
    }

    @Test
    void validatesOverridesOnlyWhenCreatingAnIndex() {
        try (var clients = mockClient(c -> when(c.hasCollection(any())).thenReturn(false, true))) {
            var store = store(Map.of());
            var overrides = Map.<String, Object>of("metric_type", "HAMMING");
            assertThatThrownBy(() -> store.createCollectionIfNotExists("new_docs", overrides))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("metric_type");
            store.createCollectionIfNotExists("existing_docs", overrides);
            var client = clients.constructed().get(0);
            verify(client, never()).createCollection(any());
            verify(client).loadCollection(load.capture());
            assertThat(load.getValue().getTimeout()).isEqualTo(120000L);
            store.close();
        }
    }

    @Test
    void resolvesTheIndexMetricForTextAndVectorQueries() throws Exception {
        var index =
                DescribeIndexResp.IndexDesc.builder()
                        .fieldName("vec")
                        .metricType(MetricType.L2)
                        .build();
        var response = DescribeIndexResp.builder().indexDescriptions(List.of(index)).build();
        try (var clients =
                mockClient(
                        c -> {
                            when(c.describeIndex(any())).thenReturn(response);
                            when(c.search(any())).thenReturn(searchHit(4f));
                        })) {
            var context = mock(ResourceContext.class);
            var model = embeddingModel();
            when(context.getResource("model", ResourceType.EMBEDDING_MODEL)).thenReturn(model);
            var store = yamlStore(context);
            store.open();
            assertThat(store.getEmbeddingModel()).isSameAs(model);
            var hits = store.query(new VectorStoreQuery("Milvus is a vector database", 1));
            assertThat(hits.getDocuments()).extracting(Document::getScore).containsExactly(0.2f);
            assertThat(store.queryEmbedding(new float[] {1, 0}, 1, "other", null, Map.of()))
                    .extracting(Document::getScore)
                    .containsExactly(0.2f);

            var client = clients.constructed().get(0);
            ArgumentCaptor<DescribeIndexReq> describe = ArgumentCaptor.captor();
            verify(client, times(2)).describeIndex(describe.capture());
            assertThat(describe.getAllValues())
                    .extracting(DescribeIndexReq::getCollectionName)
                    .containsExactly("articles", "other");
            assertThat(describe.getValue().getDatabaseName()).isEqualTo("catalog");
            assertThat(describe.getValue().getFieldName()).isEqualTo("vec");
            verify(client, times(2)).search(search.capture());
            for (var request : search.getAllValues()) {
                assertThat(request.getMetricType()).isEqualTo(MetricType.L2);
                assertThat(request.getSearchParams()).isEqualTo(Map.of("nprobe", 4));
                assertThat(request.getAnnsField()).isEqualTo("vec");
                assertThat(request.getDatabaseName()).isEqualTo("catalog");
                assertThat(request.getConsistencyLevel()).isEqualTo(ConsistencyLevel.STRONG);
            }
            store.close();
        }
    }

    @Test
    void searchParamsOverridesStayLocal() {
        Map<String, Object> configured = Map.of("nprobe", 4, "radius", 0.5);
        var defaults = new HashMap<>(configured);
        try (var clients = mockClient(c -> when(c.search(any())).thenReturn(searchHit(4f)))) {
            var store = store(Map.of("search_params", defaults));
            defaults.clear();
            Map<String, Object> args = Map.of("metric_type", "L2");
            Map<String, Object> override = Map.of("metric_type", "IP", "nprobe", 8);

            assertThat(firstHit(store, args).getScore()).isEqualTo(0.2f);
            assertThat(firstHit(store, Map.of("search_params", override)).getScore()).isEqualTo(4f);
            firstHit(store, Map.of("metric_type", "L2", "search_params", Map.of()));
            assertThat(firstHit(store, args).getScore()).isEqualTo(0.2f);

            var client = clients.constructed().get(0);
            verify(client, never()).describeIndex(any());
            verify(client, times(4)).search(search.capture());
            assertThat(search.getAllValues())
                    .extracting(SearchReq::getSearchParams)
                    .containsExactly(configured, Map.of("nprobe", 8), Map.of(), configured);
            assertThat(store.getStoreKwargs()).containsOnly(entry("search_params", configured));
            assertThatThrownBy(
                            () -> ((Map<?, ?>) store.getStoreKwargs().get("search_params")).clear())
                    .isInstanceOf(UnsupportedOperationException.class);
            store.close();
        }
    }

    @Test
    void explicitQueryMetricsSkipLookupAndDriveScoreConversion() {
        try (var clients =
                mockClient(
                        c -> {
                            when(c.search(any()))
                                    .thenReturn(
                                            searchHit(-0.5f), searchHit(4f), searchHit(Float.NaN));
                        })) {
            var store = store(Map.of("metric_type", "COSINE"));
            assertThat(firstHit(store, Map.of("metric_type", "ip")).getScore()).isEqualTo(-0.5f);
            Map<String, Object> params = Map.of("metric_type", "l2", "nprobe", 4);
            Map<String, Object> args = Map.of("metric_type", "IP", "search_params", params);
            assertThat(firstHit(store, args).getScore()).isEqualTo(0.2f);
            var json = new JsonObject();
            json.addProperty("metric_type", "COSINE");
            json.addProperty("nprobe", 4);
            var invalidScore = firstHit(store, Map.of("search_params", json));
            assertThat(json.get("metric_type").getAsString()).isEqualTo("COSINE");
            assertThat(invalidScore.getScore()).isNull();
            Map<String, Object> invalid = Map.of("search_params", Map.of("metric_type", "BM25"));
            assertThatThrownBy(() -> firstHit(store, invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("metric_type");

            var client = clients.constructed().get(0);
            verify(client, never()).describeIndex(any());
            verify(client, times(3)).search(search.capture());
            assertThat(search.getAllValues())
                    .extracting(SearchReq::getMetricType)
                    .containsExactly(MetricType.IP, MetricType.L2, MetricType.COSINE);
            assertThat(search.getAllValues().get(1).getSearchParams())
                    .isEqualTo(Map.of("nprobe", 4));
            assertThat(search.getValue().getSearchParams()).isEqualTo(Map.of("nprobe", 4L));
            store.close();
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = ErrorCode.class,
            names = {"RPC_ERROR", "TIMEOUT"})
    void unavailableIndexMetadataPreservesHitsWithoutGuessingScores(ErrorCode error) {
        var lookupFailure = new MilvusClientException(error, "describe failed");
        var searchFailure = new MilvusClientException(ErrorCode.SERVER_ERROR, "search failed");
        try (var clients =
                mockClient(
                        c -> {
                            when(c.describeIndex(any()))
                                    .thenThrow(lookupFailure)
                                    .thenReturn(DescribeIndexResp.builder().build());
                            when(c.search(any()))
                                    .thenReturn(searchHit(4f))
                                    .thenThrow(searchFailure);
                        })) {
            var store = store(Map.of());
            var hit = firstHit(store, Map.of());
            assertThat(hit.getId()).isEqualTo("doc");
            assertThat(hit.getScore()).isNull();
            verify(clients.constructed().get(0)).search(search.capture());
            assertThat(search.getValue().getMetricType()).isNull();
            assertThatThrownBy(() -> firstHit(store, Map.of())).isSameAs(searchFailure);
            store.close();
        }
    }

    private static Document firstHit(MilvusVectorStore store, Map<String, Object> args) {
        return store.queryEmbedding(new float[] {1, 0}, 1, null, null, args).get(0);
    }

    private static SearchResp searchHit(float score) {
        SearchResp.SearchResult hit =
                SearchResp.SearchResult.builder().id("doc").score(score).build();
        return SearchResp.builder().searchResults(List.of(List.of(hit))).build();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testCreateCollectionUsesShardCount() throws Exception {
        String collection = collectionName("shard_count");
        MilvusVectorStore store = openStore(collection);
        MilvusClientV2 client = newClient();
        try {
            store.createCollectionIfNotExists(collection, Map.of("num_shards", 2));

            DescribeCollectionResp resp =
                    client.describeCollection(
                            DescribeCollectionReq.builder().collectionName(collection).build());
            Assertions.assertEquals(2, resp.getShardsNum());
        } finally {
            store.deleteCollection(collection);
            store.close();
            client.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testCreateCollectionUsesMetadataJsonIndex() throws Exception {
        String collection = collectionName("metadata_json_index");
        var store =
                openStore(
                        collection,
                        Map.of(
                                "metadata_index_cast_types",
                                Map.of("source", "VARCHAR", "score", "DOUBLE")));
        MilvusClientV2 client = newClient();
        try {
            store.createCollectionIfNotExists(collection, Map.of());

            var indexes =
                    client.describeIndex(
                            DescribeIndexReq.builder()
                                    .collectionName(collection)
                                    .fieldName(MilvusVectorStore.DEFAULT_METADATA_FIELD)
                                    .build());
            assertMetadataIndex(indexes, "metadata_json_index", "metadata", "JSON");
            for (String key :
                    List.of("user_id", "agent_id", "run_id", "actor_id", "category", "source")) {
                assertMetadataIndex(
                        indexes,
                        String.format("metadata_%s_json_index", key),
                        String.format("metadata[\"%s\"]", key),
                        "VARCHAR");
            }
            assertMetadataIndex(
                    indexes, "metadata_score_json_index", "metadata[\"score\"]", "DOUBLE");
        } finally {
            store.deleteCollection(collection);
            store.close();
            client.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testCollectionManagement() throws Exception {
        String collection = collectionName("collection_management");
        MilvusVectorStore store = openStore(collection);

        try {
            createCollection(store, collection);
            Assertions.assertTrue(
                    store.get(null, collection, null, 10, Collections.emptyMap()).isEmpty());

            store.deleteCollection(collection);

            Assertions.assertThrows(
                    Exception.class,
                    () -> store.get(null, collection, null, 10, Collections.emptyMap()));
        } finally {
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testCreateCollectionIfNotExistsLoadsReleasedCollection() throws Exception {
        String collection = collectionName("load_released");
        MilvusVectorStore store = openStore(collection);
        MilvusClientV2 client = newClient();

        try {
            createCollection(store, collection);
            store.add(
                    List.of(
                            new Document(
                                    "Milvus is a vector database",
                                    Map.of("category", "database"),
                                    "doc1")),
                    collection,
                    Collections.emptyMap());

            client.releaseCollection(
                    ReleaseCollectionReq.builder()
                            .collectionName(collection)
                            .async(Boolean.FALSE)
                            .build());
            Assertions.assertFalse(
                    client.getLoadState(
                            GetLoadStateReq.builder().collectionName(collection).build()));

            createCollection(store, collection);
            Assertions.assertTrue(
                    client.getLoadState(
                            GetLoadStateReq.builder().collectionName(collection).build()));

            List<Document> loaded =
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, loaded.size());
            assertDocument(
                    loaded.get(0),
                    "doc1",
                    "Milvus is a vector database",
                    Map.of("category", "database"));
        } finally {
            store.deleteCollection(collection);
            store.close();
            client.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testDocumentManagement() throws Exception {
        String collection = collectionName("document_management");
        MilvusVectorStore store = openStore(collection);

        try {
            createCollection(store, collection);

            store.add(
                    List.of(
                            new Document(
                                    "Milvus is a vector database",
                                    Map.of("category", "database", "source", "test"),
                                    "doc1"),
                            new Document(
                                    "Apache Flink Agents is an AI framework",
                                    Map.of("category", "ai-agent", "source", "test"),
                                    "doc2")),
                    collection,
                    Collections.emptyMap());

            List<Document> all = store.get(null, collection, null, 10, Collections.emptyMap());
            Assertions.assertEquals(2, all.size());
            assertDocument(
                    documentById(all, "doc1"),
                    "doc1",
                    "Milvus is a vector database",
                    Map.of("category", "database", "source", "test"));
            assertDocument(
                    documentById(all, "doc2"),
                    "doc2",
                    "Apache Flink Agents is an AI framework",
                    Map.of("category", "ai-agent", "source", "test"));

            List<Document> byId =
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, byId.size());
            assertDocument(
                    byId.get(0),
                    "doc1",
                    "Milvus is a vector database",
                    Map.of("category", "database", "source", "test"));

            Map<String, Object> filters = Map.of("category", "database");
            assertThat(store.getByIds(List.of())).isEmpty();
            assertThat(store.get(List.of(), collection, filters, 1, Map.of())).isEmpty();
            store.deleteByIds(List.of());
            store.delete(List.of(), collection, filters, Map.of());
            assertThat(store.get(null, collection, null, 10, Map.of()))
                    .extracting(Document::getId)
                    .containsExactlyInAnyOrder("doc1", "doc2");

            store.delete(List.of("doc1"), collection, null, Collections.emptyMap());
            List<Document> remaining =
                    store.get(null, collection, null, 10, Collections.emptyMap());
            Assertions.assertEquals(1, remaining.size());
            assertDocument(
                    remaining.get(0),
                    "doc2",
                    "Apache Flink Agents is an AI framework",
                    Map.of("category", "ai-agent", "source", "test"));

            store.delete(null, collection, null, Collections.emptyMap());
            Assertions.assertTrue(
                    store.get(null, collection, null, 10, Collections.emptyMap()).isEmpty());
        } finally {
            store.deleteCollection(collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testFiltersDsl() throws Exception {
        String collection = collectionName("filters_dsl");
        MilvusVectorStore store = openStore(collection);

        try {
            createCollection(store, collection);

            String user = "Alice \"A\"\\team\n研发";
            Map<String, Object> filters =
                    Map.of(
                            "user_id", user, "active", true, "count", 2L, "weight", 1.25, "ratio",
                            0.5f);
            var other = new HashMap<>(filters);
            other.put("user_id", "bob");
            store.add(
                    List.of(
                            new Document("Milvus is a vector database", filters, "doc_alice"),
                            new Document(
                                    "Apache Flink Agents is an AI framework", other, "doc_bob")),
                    collection,
                    Map.of());

            assertThat(store.get(null, collection, filters, 10, Map.of()))
                    .extracting(Document::getId)
                    .containsExactly("doc_alice");
            float[] vector = {1, 0, 0, 0, 0};
            assertThat(store.queryEmbedding(vector, 5, collection, filters, Map.of()))
                    .extracting(Document::getId)
                    .containsExactly("doc_alice");

            store.delete(null, collection, filters, Map.of());
            assertThat(store.get(null, collection, null, 10, Map.of()))
                    .extracting(Document::getId)
                    .containsExactly("doc_bob");
        } finally {
            store.deleteCollection(collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testAddGeneratesIdsForDocumentsWithoutIds() throws Exception {
        String collection = collectionName("generated_ids");
        MilvusVectorStore store = openStore(collection);

        try {
            createCollection(store, collection);

            List<String> ids =
                    store.add(
                            List.of(
                                    new Document(
                                            "Milvus is a vector database",
                                            Map.of("category", "database"),
                                            null)),
                            collection,
                            Collections.emptyMap());

            Assertions.assertEquals(1, ids.size());
            Assertions.assertNotNull(ids.get(0));
            Assertions.assertFalse(ids.get(0).isEmpty());

            List<Document> stored =
                    store.get(List.of(ids.get(0)), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, stored.size());
            assertDocument(
                    stored.get(0),
                    ids.get(0),
                    "Milvus is a vector database",
                    Map.of("category", "database"));
        } finally {
            store.deleteCollection(collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testAddPreservesCallerProvidedId() throws Exception {
        String collection = collectionName("add_with_id");
        MilvusVectorStore store = openStore(collection);

        try {
            createCollection(store, collection);

            Document document =
                    new Document(
                            "Milvus is a vector database", Map.of("category", "database"), "doc1");
            List<String> ids = store.add(List.of(document), collection, Collections.emptyMap());
            Assertions.assertEquals(List.of("doc1"), ids);

            List<Document> stored =
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, stored.size());
            assertDocument(
                    stored.get(0),
                    "doc1",
                    "Milvus is a vector database",
                    Map.of("category", "database"));
        } finally {
            store.deleteCollection(collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testExtraArgsCollectionDoesNotOverrideTargetCollection() throws Exception {
        String collection = collectionName("target_collection");
        String ignoredCollection = collectionName("ignored_collection");
        MilvusVectorStore store = openStore(collection);

        try {
            createCollection(store, collection);

            List<String> ids =
                    store.add(
                            List.of(
                                    new Document(
                                            "Milvus is a vector database",
                                            Map.of("category", "database"),
                                            "doc1")),
                            null,
                            Map.of("collection", ignoredCollection));
            Assertions.assertEquals(List.of("doc1"), ids);

            List<Document> stored =
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, stored.size());
            assertDocument(
                    stored.get(0),
                    "doc1",
                    "Milvus is a vector database",
                    Map.of("category", "database"));
        } finally {
            dropCollectionQuietly(store, collection);
            dropCollectionQuietly(store, ignoredCollection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testUpdateOverwritesExistingDocument() throws Exception {
        String collection = collectionName("update_overwrite");
        MilvusVectorStore store = openStore(collection);

        try {
            createCollection(store, collection);

            Document original =
                    new Document(
                            "Milvus is a vector database", Map.of("category", "database"), "doc1");
            store.add(List.of(original), collection, Collections.emptyMap());

            Document rewritten =
                    new Document(
                            "Milvus stores dense vectors", Map.of("category", "updated"), "doc1");
            store.update(List.of(rewritten), collection, Collections.emptyMap());

            List<Document> after =
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, after.size());
            Assertions.assertEquals("Milvus stores dense vectors", after.get(0).getContent());
            Assertions.assertEquals("updated", after.get(0).getMetadata().get("category"));
        } finally {
            store.deleteCollection(collection);
            store.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"L2, 0.2", "COSINE, -1.0", "IP, -1.0"})
    @EnabledIfEnvironmentVariable(named = "MILVUS_URI", matches = ".+")
    void testQueryEmbeddingPopulatesScore(String metric, float oppositeScore) throws Exception {
        String collection = collectionName("score");
        MilvusVectorStore store = openStore(collection);
        Map<String, Object> args = Map.of("metric_type", metric);
        // Converting these two IDs to double would collapse them to the same value.
        long sourceId = 9_007_199_254_740_993L;
        float[] query = {1, 0, 0, 0, 0};
        try {
            store.createCollectionIfNotExists(collection, args);
            store.addEmbedding(
                    List.of(
                            new Document("same", Map.of("source_id", sourceId), "doc1", query),
                            new Document(
                                    "opposite",
                                    Map.of("source_id", sourceId - 1),
                                    "doc2",
                                    new float[] {-1, 0, 0, 0, 0})),
                    collection,
                    Map.of());

            List<Document> hits = store.queryEmbedding(query, 2, collection, null, args);
            assertThat(hits).extracting(Document::getId).containsExactly("doc1", "doc2");
            assertThat(hits).extracting(Document::getScore).containsExactly(1.0f, oppositeScore);
            assertThat(hits)
                    .extracting(doc -> doc.getMetadata().get("source_id"))
                    .containsExactly(sourceId, sourceId - 1);

            assertThat(store.queryEmbedding(query, 2, null, null, Map.of())).isEqualTo(hits);
            String text = "Milvus is a vector database";
            assertThat(store.query(new VectorStoreQuery(text, 2)).getDocuments()).isEqualTo(hits);
            Map<String, Object> override = Map.of("metric_type", "COSINE", "search_params", args);
            assertThat(store.queryEmbedding(query, 2, collection, null, override)).isEqualTo(hits);
            if ("L2".equals(metric)) {
                var mismatch =
                        new VectorStoreQuery(text, 2, collection, Map.of("metric_type", "COSINE"));
                assertThatThrownBy(() -> store.query(mismatch))
                        .isInstanceOf(MilvusClientException.class)
                        .hasMessageContaining("metric");
            }

            var byId = store.getByIds(List.of("doc1"), collection);
            assertThat(byId).singleElement().extracting(Document::getScore).isNull();
            assertThat(byId.get(0).getMetadata()).containsEntry("source_id", sourceId);
        } finally {
            store.deleteCollection(collection);
            store.close();
        }
    }

    private static MilvusClientV2 newClient() {
        return new MilvusClientV2(ConnectConfig.builder().uri(System.getenv("MILVUS_URI")).build());
    }

    private static MilvusVectorStore openStore(String collection) throws Exception {
        return openStore(collection, Map.of());
    }

    private static MilvusVectorStore openStore(String collection, Map<String, Object> overrides)
            throws Exception {
        var descriptor =
                ResourceDescriptor.Builder.newBuilder(MilvusVectorStoreConfiguration.RESOURCE_NAME)
                        .addInitialArgument("embedding_model", "embeddingModel")
                        .addInitialArgument("uri", System.getenv("MILVUS_URI"))
                        .addInitialArgument("collection", collection)
                        .addInitialArgument("dims", 5)
                        // Test-only: avoid timing-sensitive assertions after insert/update.
                        // Production should use the default BOUNDED consistency unless
                        // immediate read-after-write visibility is required.
                        .addInitialArgument("consistency_level", "STRONG");
        overrides.forEach(descriptor::addInitialArgument);
        var store =
                new MilvusVectorStore(
                        descriptor.build(),
                        TestResourceContexts.fromGetResource((name, type) -> embeddingModel()));
        store.open();
        return store;
    }

    private static void createCollection(MilvusVectorStore store, String collection) {
        store.createCollectionIfNotExists(collection, Map.of());
    }

    private static String collectionName(String prefix) {
        return "fa_milvus_" + prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static Document documentById(List<Document> documents, String id) {
        return documents.stream()
                .filter(d -> id.equals(d.getId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing document " + id));
    }

    private static void assertDocument(
            Document document, String id, String content, Map<String, Object> metadata) {
        Assertions.assertEquals(id, document.getId());
        Assertions.assertEquals(content, document.getContent());
        Assertions.assertEquals(metadata, document.getMetadata());
        Assertions.assertNull(document.getScore());
    }

    private static void assertMetadataIndex(
            DescribeIndexResp indexes, String name, String path, String cast) {
        var index = indexes.getIndexDescByIndexName(name);
        assertThat(index).as(name).isNotNull();
        assertThat(index.getFieldName()).isEqualTo(MilvusVectorStore.DEFAULT_METADATA_FIELD);
        assertThat(index.getIndexType()).isEqualTo(IndexParam.IndexType.AUTOINDEX);
        assertThat(index.getExtraParams())
                .containsEntry("json_path", path)
                .containsEntry("json_cast_type", cast);
    }

    private static void dropCollectionQuietly(MilvusVectorStore store, String collection) {
        try {
            store.deleteCollection(collection);
        } catch (Exception ignored) {
            // Best-effort cleanup for negative-path assertions.
        }
    }

    private static TestingEmbeddingModelSetup embeddingModel() {
        return new TestingEmbeddingModelSetup(
                Map.of(
                        "Milvus is a vector database", new float[] {1.0f, 0.0f, 0.0f, 0.0f, 0.0f},
                        "Milvus stores dense vectors", new float[] {1.0f, 0.0f, 0.0f, 0.0f, 0.0f},
                        "Apache Flink Agents is an AI framework",
                                new float[] {0.0f, 1.0f, 0.0f, 0.0f, 0.0f}));
    }
}
