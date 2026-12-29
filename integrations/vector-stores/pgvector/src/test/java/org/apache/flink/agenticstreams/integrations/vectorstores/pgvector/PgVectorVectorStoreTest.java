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
package org.apache.flink.agenticstreams.integrations.vectorstores.pgvector;

import org.apache.flink.agenticstreams.api.embedding.model.TestingEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Tests for {@link PgVectorVectorStore}. The live tests need a PostgreSQL server with the pgvector
 * extension and are enabled by {@code PGVECTOR_URI} (a JDBC URL); {@code PGVECTOR_USERNAME} and
 * {@code PGVECTOR_PASSWORD} default to {@code postgres}. {@code tools/docker/pgvector} starts one.
 */
public class PgVectorVectorStoreTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);
    private static final String LIVE = "PGVECTOR_URI";
    // Credentials embedded in the JDBC URL never surface through the store kwargs.
    private static final String JDBC_URL =
            "jdbc:postgresql://db:5433/agents?user=original&password=old&connectTimeout=4&loginTimeout=5&socketTimeout=6";
    private static final Map<String, Object> JDBC_OPTIONS =
            Map.ofEntries(
                    entry("uri", JDBC_URL),
                    entry("username", "user"),
                    entry("password", "new"),
                    // Timeouts are connection settings and stay out of the store kwargs.
                    entry("connect_timeout_s", "3"),
                    entry("socket_timeout_s", 0));

    @Test
    void testDefaults() {
        var store = newStore(Map.of());
        assertThat(store.getDefaultCollection()).isEqualTo("flink_agents_pgvector_collection");
        assertThat(store.getStoreKwargs())
                .isEqualTo(Map.of("metric_type", "COSINE", "iterative_scan", "RELAXED_ORDER"));
        var source = new PgVectorVectorStoreConfiguration(Map.of()).createDataSource();
        assertThat(source.getServerNames()).containsExactly("localhost");
        assertThat(source.getPortNumbers()).containsExactly(5432);
        assertThat(source.getDatabaseName()).isEqualTo("postgres");
    }

    @Test
    void testConstructorAndStoreKwargs() {
        var options = new HashMap<>(JDBC_OPTIONS);
        options.put("collection", "test_collection");
        options.put("metric_type", "ip");
        options.put("index_params", Map.of("m", 16));
        options.put("iterative_scan", "strict_order");
        var store = newStore(options);
        assertThat(store.getDefaultCollection()).isEqualTo("test_collection");
        // Credentials never travel with the store kwargs.
        assertThat(store.getStoreKwargs())
                .isEqualTo(Map.of("metric_type", "IP", "iterative_scan", "STRICT_ORDER"));
    }

    @Test
    void testClosedStoreRejectsReads() {
        var store = newStore(Map.of());
        store.close();
        // A closed store does not quietly reopen a connection.
        assertThatThrownBy(() -> store.get(List.of("x"), null, null, null, Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    @Test
    void testDataSourceOverrides() {
        var defaults =
                new PgVectorVectorStoreConfiguration(Map.of("uri", JDBC_URL)).createDataSource();
        assertThat(defaults.getDatabaseName()).isEqualTo("agents");
        assertThat(defaults.getServerNames()).containsExactly("db");
        assertThat(defaults.getPortNumbers()).containsExactly(5433);
        assertThat(defaults.getUser()).isEqualTo("original");
        assertThat(defaults.getPassword()).isEqualTo("old");
        assertThat(defaults.getConnectTimeout()).isEqualTo(4);
        assertThat(defaults.getLoginTimeout()).isEqualTo(5);
        assertThat(defaults.getSocketTimeout()).isEqualTo(6);

        var explicit = new PgVectorVectorStoreConfiguration(JDBC_OPTIONS).createDataSource();
        assertThat(explicit.getUser()).isEqualTo("user");
        assertThat(explicit.getPassword()).isEqualTo("new");
        assertThat(explicit.getConnectTimeout()).isEqualTo(3);
        assertThat(explicit.getLoginTimeout()).isEqualTo(3);
        assertThat(explicit.getSocketTimeout()).isZero();
    }

    @Test
    void testArgumentValidation() {
        assertInvalid("embedding_model", " ");
        assertInvalid("collection", "docs; DROP TABLE x");
        assertInvalid("collection", "t".repeat(64));
        assertInvalid("content_field", "id");
        assertInvalid("metadata_field", "embedding");
        assertInvalid("vector_field", "embedding\"");
        // Indexed columns must leave room for a unique index name on any table.
        assertInvalid(
                "vector_field", "v".repeat(PgVectorVectorStore.MAX_INDEXED_COLUMN_LENGTH + 1));
        assertInvalid("dims", 0);
        assertInvalid("index_type", "FLAT");
        assertInvalid("index_params", Map.of("m", "16); DROP TABLE x"));
        assertInvalid("index_params", Map.of("m", 16.5));
        assertInvalid("index_params", Map.of(1, 16));
        assertInvalid("index_params", Map.of("m", Double.MAX_VALUE));
        assertInvalid("index_params", "m=16");
        assertInvalid("connect_timeout_s", -1);
        assertInvalid("socket_timeout_s", -1);
        assertThatThrownBy(
                        () -> newStore(Map.of("uri", "postgresql://svc:S3cret@localhost/postgres")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("jdbc:postgresql:")
                .hasMessageNotContaining("S3cret");
        // pgjdbc's short and socket forms are accepted as given.
        newStore(Map.of("uri", "jdbc:postgresql:agents"));
        newStore(Map.of("uri", "jdbc:postgresql:///agents?host=/var/run/postgresql"));
    }

    private static void assertInvalid(String key, Object value) {
        assertThatThrownBy(() -> newStore(Collections.singletonMap(key, value)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void testTableOverrides() {
        // Wide vectors are fine without an index; integral floats normalize to integers.
        Map<String, Object> params = new HashMap<>(Map.of("m", 16.0));
        var config =
                new PgVectorVectorStoreConfiguration(
                        Map.of("dims", 3072, "index_type", "NONE", "index_params", params));
        params.clear();
        assertThat(config.indexParams(Map.of("index_params", Map.of("lists", 4))))
                .isEqualTo(Map.of("lists", 4L));
        assertThat(config.indexParams(Map.of())).isEqualTo(Map.of("m", 16L));

        // Wide vectors are only rejected when a table with an index would actually be created
        // (checked live below); the constructor and the schema check accept them.
        var store = newStore(Map.of("dims", 3072));
        Map<String, Object> nullDims = Collections.singletonMap("dims", null);
        assertThatThrownBy(() -> store.createCollectionIfNotExists("docs", nullDims))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dims");
        Map<String, Object> invalidMetric = Map.of("metric_type", "DOT");
        assertThatThrownBy(
                        () -> store.queryEmbedding(new float[] {1}, 1, null, null, invalidMetric))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("metric_type");
    }

    @Test
    void testVersionComparison() {
        assertThat(PgVectorVectorStore.isAtLeast("0.8.6", new int[] {0, 8})).isTrue();
        assertThat(PgVectorVectorStore.isAtLeast("v0.8.1", new int[] {0, 8})).isTrue();
        assertThat(PgVectorVectorStore.isAtLeast("0.8", new int[] {0, 8})).isTrue();
        assertThat(PgVectorVectorStore.isAtLeast("1.0.0", new int[] {0, 8})).isTrue();
        assertThat(PgVectorVectorStore.isAtLeast("0.7.4", new int[] {0, 8})).isFalse();
        assertThat(PgVectorVectorStore.isAtLeast(null, new int[] {0, 8})).isFalse();
    }

    @Test
    void testIndexNamesStayUniqueWithinIdentifierLimit() {
        assertThat(PgVectorVectorStore.indexName("docs", "embedding"))
                .isEqualTo("docs_embedding_idx");
        String longTable = "fa_pgvector_" + "x".repeat(50);
        String vectorIndex = PgVectorVectorStore.indexName(longTable, "embedding");
        String metadataIndex = PgVectorVectorStore.indexName(longTable, "metadata");
        assertThat(vectorIndex.length()).isLessThanOrEqualTo(63);
        assertThat(metadataIndex.length()).isLessThanOrEqualTo(63);
        assertThat(vectorIndex).endsWith("_embedding_idx").isNotEqualTo(metadataIndex);
        // Distinct long tables never share an index name.
        assertThat(PgVectorVectorStore.indexName(longTable + "a", "embedding"))
                .isNotEqualTo(PgVectorVectorStore.indexName(longTable + "b", "embedding"));
    }

    @Test
    void testFiltersCompileToContainmentJson() {
        var store = newStore(Map.of("collection", "docs"));
        assertThat(store.filtersToJson(null)).isNull();
        assertThat(store.filtersToJson(Map.of())).isNull();
        assertThat(store.filtersToJson(Map.of("category", "docs")))
                .isEqualTo("{\"category\":\"docs\"}");
        assertThat(store.filtersToJson(Map.of("count", 3))).isEqualTo("{\"count\":3}");
        assertThatThrownBy(() -> store.filtersToJson(Map.of("nested", Map.of("a", 1))))
                .isInstanceOf(UnsupportedOperationException.class);
        // A list would turn containment into a subset match, which is not equality.
        assertThatThrownBy(() -> store.filtersToJson(Map.of("tags", List.of("a"))))
                .isInstanceOf(UnsupportedOperationException.class);
        Map<String, Object> withNull = new HashMap<>();
        withNull.put("category", null);
        assertThatThrownBy(() -> store.filtersToJson(withNull))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void testVectorLiteralAndScores() {
        assertThat(PgVectorVectorStore.vectorLiteral(new float[] {1.0f, -0.5f, 0.25f}))
                .isEqualTo("[1.0,-0.5,0.25]");
        assertThat(PgVectorVectorStore.vectorLiteral(new float[0])).isEqualTo("[]");
        assertThatThrownBy(() -> PgVectorVectorStore.vectorLiteral(new float[] {Float.NaN}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("finite");
        assertThat(PgVectorVectorStore.MetricType.COSINE.toScore(0.25))
                .isCloseTo(0.75f, within(1e-6f));
        assertThat(PgVectorVectorStore.MetricType.L2.toScore(3.0)).isEqualTo(0.25f);
        assertThat(PgVectorVectorStore.MetricType.L2.toScore(-1.0)).isNull();
        assertThat(PgVectorVectorStore.MetricType.IP.toScore(Double.MAX_VALUE)).isNull();
        assertThat(PgVectorVectorStore.MetricType.IP.toScore(-3.0)).isCloseTo(3.0f, within(1e-6f));
        assertThat(PgVectorVectorStore.MetricType.COSINE.getOperator()).isEqualTo("<=>");
        assertThat(PgVectorVectorStore.MetricType.L2.getOperatorClass()).isEqualTo("vector_l2_ops");
    }

    /**
     * The search statement re-sorts the materialized CTE by {@code <distance> + 0}: on PostgreSQL
     * 17+ a bare {@code ORDER BY <distance>} is dropped as redundant with the CTE's ordering (the
     * plan has no Sort node), and a relaxed iterative scan then returns rows out of order.
     */
    @Test
    void testSearchSqlReSortsTheMaterializedCteWithPlusZero() {
        var store = newStore(Map.of());
        assertThat(store.searchSql("docs", PgVectorVectorStore.MetricType.COSINE, true))
                .isEqualTo(
                        "WITH hits AS MATERIALIZED (SELECT \"id\", \"content\", \"metadata\","
                                + " \"embedding\" <=> ?::vector AS \"distance\" FROM"
                                + " \"public\".\"docs\" WHERE \"metadata\" @> ?::jsonb ORDER BY"
                                + " \"distance\" LIMIT ?) SELECT * FROM hits ORDER BY \"distance\""
                                + " + 0");
        assertThat(store.searchSql("docs", PgVectorVectorStore.MetricType.L2, false))
                .doesNotContain("WHERE")
                .contains("<->")
                .endsWith("ORDER BY \"distance\" + 0");
        // The alias never collides with a configured column.
        var clashing = newStore(Map.of("content_field", "distance"));
        assertThat(clashing.searchSql("docs", PgVectorVectorStore.MetricType.COSINE, false))
                .contains("AS \"distance_\"")
                .endsWith("ORDER BY \"distance_\" + 0");
        // ... and keeps stepping while the candidate is taken, so no two CTE columns share a name.
        var twice = newStore(Map.of("id_field", "distance", "content_field", "distance_"));
        assertThat(twice.searchSql("docs", PgVectorVectorStore.MetricType.COSINE, false))
                .contains("AS \"distance__\"")
                .endsWith("ORDER BY \"distance__\" + 0");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testCollectionManagement() throws Exception {
        String collection = collectionName("collection_management");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            // Creating again is a no-op, with or without options.
            store.createCollectionIfNotExists(collection, Map.of());
            store.createCollectionIfNotExists(collection, null);
            assertThat(store.schemaMismatches(collection, null)).isEmpty();
            Assertions.assertTrue(
                    store.get(null, collection, null, 10, Collections.emptyMap()).isEmpty());
            assertThat(indexes(collection))
                    .containsEntry(
                            PgVectorVectorStore.indexName(collection, "embedding"),
                            "hnsw/vector_cosine_ops")
                    .containsEntry(
                            PgVectorVectorStore.indexName(collection, "metadata"), "gin/jsonb_ops");
            store.deleteCollection(collection);
            Assertions.assertThrows(
                    Exception.class,
                    () -> store.get(null, collection, null, 10, Collections.emptyMap()));
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testExistingTableMismatchesAreReported() throws Exception {
        String collection = collectionName("mismatch");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of("metric_type", "L2"));
            assertThat(store.schemaMismatches(collection, Map.of("metric_type", "L2"))).isEmpty();
            // IF NOT EXISTS keeps the L2 table; a COSINE store on it has no usable index and a
            // different width, and both facts are reported (and logged by create).
            store.createCollectionIfNotExists(collection, Map.of("dims", 7));
            // ... and nothing was added to it: still one vector index, the L2 one.
            assertThat(indexes(collection).values()).containsOnlyOnce("hnsw/vector_l2_ops");
            assertThat(indexes(collection).values()).doesNotContain("hnsw/vector_cosine_ops");
            List<String> mismatches = store.schemaMismatches(collection, Map.of("dims", 7));
            assertThat(mismatches).hasSize(2);
            assertThat(mismatches.get(0)).contains("vector(5)").contains("vector(7)");
            assertThat(mismatches.get(1)).contains("vector_cosine_ops").contains("vector_l2_ops");
            // A store configured for wider vectors than an index allows can still describe and
            // "ensure" the existing table; only creating a new table enforces the index limit.
            PgVectorVectorStore wide = openStore(collection);
            try {
                wide.createCollectionIfNotExists(collection, Map.of("dims", 3072));
                assertThat(wide.schemaMismatches(collection, Map.of("dims", 3072)))
                        .isNotEmpty()
                        .noneMatch(m -> m.contains("2000-dimension"));
                assertThatThrownBy(
                                () ->
                                        wide.createCollectionIfNotExists(
                                                collectionName("wide"), Map.of("dims", 3072)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("2000-dimension limit");
            } finally {
                wide.close();
            }
            // Without an index requirement only the column is checked.
            assertThat(store.schemaMismatches(collection, Map.of("index_type", "NONE"))).isEmpty();
            // A non-table relation squatting on the name is an error, not "create it".
            String viewName = collectionName("view");
            try (Connection admin = adminConnection();
                    Statement statement = admin.createStatement()) {
                statement.execute("CREATE VIEW public.\"" + viewName + "\" AS SELECT 1 AS id");
            }
            try {
                assertThatThrownBy(() -> store.createCollectionIfNotExists(viewName, Map.of()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("not a table");
            } finally {
                try (Connection admin = adminConnection();
                        Statement statement = admin.createStatement()) {
                    statement.execute("DROP VIEW IF EXISTS public.\"" + viewName + "\"");
                }
            }
            // Unknown collections are reported rather than assumed fine.
            assertThat(store.schemaMismatches(collectionName("absent"), Map.of()))
                    .singleElement()
                    .asString()
                    .contains("does not exist");
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testCreateCollectionHonoursIndexArguments() throws Exception {
        String collection = collectionName("index_args");
        var desc =
                liveDescriptor(System.getenv(LIVE))
                        .addInitialArgument("metric_type", "IP")
                        .addInitialArgument("index_params", Map.of("m", 12))
                        .build();
        var store = new PgVectorVectorStore(desc, NOOP);
        String other = collectionName("index_defaults");
        try {
            store.open();
            store.createCollectionIfNotExists(
                    collection,
                    Map.of(
                            "dims", "5",
                            "metric_type", "L2",
                            "index_type", "IVFFLAT",
                            "index_params", Map.of("lists", 4)));
            assertVectorIndex(collection, 5, "ivfflat/vector_l2_ops", "lists=4");

            store.createCollectionIfNotExists(other, Map.of());
            assertVectorIndex(other, 768, "hnsw/vector_ip_ops", "m=12");
        } finally {
            dropCollectionQuietly(store, collection);
            dropCollectionQuietly(store, other);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testDocumentManagement() throws Exception {
        String collection = collectionName("document_management");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            store.add(
                    List.of(
                            new Document(
                                    "pgvector is a PostgreSQL extension",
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
                    "pgvector is a PostgreSQL extension",
                    Map.of("category", "database", "source", "test"));
            assertDocument(
                    documentById(all, "doc2"),
                    "doc2",
                    "Apache Flink Agents is an AI framework",
                    Map.of("category", "ai-agent", "source", "test"));

            List<Document> byId =
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, byId.size());
            Assertions.assertEquals("doc1", byId.get(0).getId());
            // An empty id list returns nothing instead of scanning the table.
            Assertions.assertTrue(
                    store.get(List.of(), collection, null, null, Collections.emptyMap()).isEmpty());

            Assertions.assertEquals(
                    1, store.get(null, collection, null, 1, Collections.emptyMap()).size());

            // An empty id list is a no-op, not a request to delete everything.
            store.delete(List.of(), collection, null, Collections.emptyMap());
            Assertions.assertEquals(
                    2, store.get(null, collection, null, 10, Collections.emptyMap()).size());

            store.delete(List.of("doc1"), collection, null, Collections.emptyMap());
            List<Document> remaining =
                    store.get(null, collection, null, 10, Collections.emptyMap());
            Assertions.assertEquals(1, remaining.size());
            Assertions.assertEquals("doc2", remaining.get(0).getId());

            store.delete(null, collection, null, Collections.emptyMap());
            Assertions.assertTrue(
                    store.get(null, collection, null, 10, Collections.emptyMap()).isEmpty());
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testFiltersDsl() throws Exception {
        String collection = collectionName("filters_dsl");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            store.add(
                    List.of(
                            new Document(
                                    "pgvector is a PostgreSQL extension",
                                    Map.of("category", "database", "user_id", "alice", "rank", 1),
                                    "doc_alice"),
                            new Document(
                                    "Apache Flink Agents is an AI framework",
                                    Map.of("category", "ai-agent", "user_id", "bob", "rank", 2),
                                    "doc_bob")),
                    collection,
                    Collections.emptyMap());

            List<Document> aliceOnly =
                    store.get(null, collection, Map.of("user_id", "alice"), 10, Map.of());
            Assertions.assertEquals(1, aliceOnly.size());
            Assertions.assertEquals("doc_alice", aliceOnly.get(0).getId());

            // Numeric equality and two-key conjunction.
            Assertions.assertEquals(
                    "doc_bob",
                    store.get(null, collection, Map.of("rank", 2), 10, Map.of()).get(0).getId());
            Assertions.assertTrue(
                    store.get(
                                    null,
                                    collection,
                                    Map.of("user_id", "alice", "category", "ai-agent"),
                                    10,
                                    Map.of())
                            .isEmpty());

            // A filter applies to similarity search too: the closest vector belongs to bob, but
            // only alice's document may be returned.
            List<Document> aliceQueried =
                    store.queryEmbedding(
                            new float[] {0.0f, 1.0f, 0.0f, 0.0f, 0.0f},
                            5,
                            collection,
                            Map.of("user_id", "alice"),
                            Collections.emptyMap());
            Assertions.assertEquals(1, aliceQueried.size());
            Assertions.assertEquals("doc_alice", aliceQueried.get(0).getId());

            store.delete(null, collection, Map.of("user_id", "alice"), Collections.emptyMap());
            List<Document> remaining = store.get(null, collection, null, 10, Map.of());
            Assertions.assertEquals(1, remaining.size());
            Assertions.assertEquals("doc_bob", remaining.get(0).getId());
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testAddGeneratesIdsAndUpdateOverwrites() throws Exception {
        String collection = collectionName("add_update");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            // add treats "" as "generate an id"; update must not upsert a row keyed "".
            assertThatThrownBy(
                            () ->
                                    store.update(
                                            List.of(
                                                    new Document(
                                                            "x",
                                                            Map.of(),
                                                            "",
                                                            new float[] {1, 0, 0, 0, 0})),
                                            collection,
                                            Collections.emptyMap()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("id");
            List<String> ids =
                    store.add(
                            List.of(
                                    new Document(
                                            "pgvector is a PostgreSQL extension",
                                            Map.of("category", "database"),
                                            null)),
                            collection,
                            Collections.emptyMap());
            Assertions.assertEquals(1, ids.size());
            Assertions.assertFalse(ids.get(0).isEmpty());
            List<Document> stored =
                    store.get(List.of(ids.get(0)), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, stored.size());

            Document original =
                    new Document(
                            "pgvector is a PostgreSQL extension",
                            Map.of("category", "database"),
                            "doc1");
            store.add(List.of(original), collection, Collections.emptyMap());
            // Adding again with an existing id replaces the row instead of failing, so a replayed
            // batch is idempotent; the new document in the same batch is stored as well.
            // Explicit embedding on its own axis: the mock maps this text to the second axis,
            // the same as the rewritten doc1 below, and a limit-1 query for that axis could then
            // legitimately return either row.
            Document fresh =
                    new Document(
                            "Apache Flink Agents is an AI framework",
                            Map.of("category", "ai"),
                            "fresh",
                            new float[] {0.0f, 0.0f, 1.0f, 0.0f, 0.0f});
            Document replayed =
                    new Document(
                            "pgvector is a PostgreSQL extension",
                            Map.of("category", "database", "replayed", true),
                            "doc1");
            Assertions.assertEquals(
                    List.of("fresh", "doc1"),
                    store.add(List.of(fresh, replayed), collection, Collections.emptyMap()));
            // The generated-id document from above, doc1 (replaced in place) and fresh.
            Assertions.assertEquals(
                    3, store.get(null, collection, null, null, Collections.emptyMap()).size());
            Assertions.assertEquals(
                    true,
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap())
                            .get(0)
                            .getMetadata()
                            .get("replayed"));
            // The same id twice in one batch stores one row, the later document winning.
            store.add(
                    List.of(
                            new Document("first", Map.of(), "twice", new float[] {0, 0, 0, 1, 0}),
                            new Document("second", Map.of(), "twice", new float[] {0, 0, 0, 0, 1})),
                    collection,
                    Collections.emptyMap());
            List<Document> twice =
                    store.get(List.of("twice"), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, twice.size());
            Assertions.assertEquals("second", twice.get(0).getContent());
            // A batch is still atomic: an unserialisable document fails the whole batch.
            Map<String, Object> unserialisable = new HashMap<>();
            unserialisable.put("self", new Object());
            assertThatThrownBy(
                            () ->
                                    store.add(
                                            List.of(
                                                    new Document(
                                                            "a",
                                                            Map.of(),
                                                            "atomic_a",
                                                            new float[] {1, 0, 0, 0, 0}),
                                                    new Document(
                                                            "b",
                                                            unserialisable,
                                                            "atomic_b",
                                                            new float[] {0, 1, 0, 0, 0})),
                                            collection,
                                            Collections.emptyMap()))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("add");
            Assertions.assertTrue(
                    store.get(List.of("atomic_a"), collection, null, null, Collections.emptyMap())
                            .isEmpty());

            Document rewritten =
                    new Document(
                            "pgvector stores dense vectors", Map.of("category", "updated"), "doc1");
            store.update(List.of(rewritten), collection, Collections.emptyMap());
            List<Document> after =
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap());
            Assertions.assertEquals(1, after.size());
            Assertions.assertEquals("pgvector stores dense vectors", after.get(0).getContent());
            Assertions.assertEquals("updated", after.get(0).getMetadata().get("category"));
            // The embedding was replaced too: the rewritten text maps to the second axis, and no
            // other row shares it, so doc1 is the unique nearest match.
            List<Document> hits =
                    store.queryEmbedding(
                            new float[] {0.0f, 1.0f, 0.0f, 0.0f, 0.0f},
                            1,
                            collection,
                            null,
                            Collections.emptyMap());
            Assertions.assertEquals("doc1", hits.get(0).getId());
            assertThat(hits.get(0).getScore()).isCloseTo(1.0f, within(1e-4f));
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testQueryOrdersByMetricAndPopulatesScore() throws Exception {
        String collection = collectionName("scores");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            store.add(
                    List.of(
                            new Document(
                                    "pgvector is a PostgreSQL extension", Map.of("src", "t"), "x"),
                            new Document(
                                    "Apache Flink Agents is an AI framework",
                                    Map.of("src", "t"),
                                    "y")),
                    collection,
                    Collections.emptyMap());

            // Query text embeds to the first axis, so "x" is nearest under every metric.
            VectorStoreQuery query =
                    new VectorStoreQuery(
                            "pgvector is a PostgreSQL extension",
                            2,
                            collection,
                            Collections.emptyMap());
            List<Document> cosine = store.query(query).getDocuments();
            Assertions.assertEquals(List.of("x", "y"), ids(cosine));
            assertThat(cosine.get(0).getScore()).isCloseTo(1.0f, within(1e-4f));
            assertThat(cosine.get(1).getScore()).isCloseTo(0.0f, within(1e-4f));

            float[] q = new float[] {1.0f, 0.0f, 0.0f, 0.0f, 0.0f};
            List<Document> l2 =
                    store.queryEmbedding(q, 2, collection, null, Map.of("metric_type", "L2"));
            Assertions.assertEquals(List.of("x", "y"), ids(l2));
            assertThat(l2.get(0).getScore()).isEqualTo(1.0f);
            assertThat(l2.get(1).getScore())
                    .isCloseTo((float) (1.0 / (1.0 + Math.sqrt(2.0))), within(1e-4f));

            List<Document> ip =
                    store.queryEmbedding(q, 2, collection, null, Map.of("metric_type", "IP"));
            Assertions.assertEquals(List.of("x", "y"), ids(ip));
            assertThat(ip.get(0).getScore()).isCloseTo(1.0f, within(1e-4f));
            assertThat(ip.get(1).getScore()).isCloseTo(0.0f, within(1e-4f));

            // Reads that are not searches carry no score.
            List<Document> byId =
                    store.get(List.of("x"), collection, null, null, Collections.emptyMap());
            Assertions.assertNull(byId.get(0).getScore());

            // An externally inserted row without a vector is skipped by an HNSW index scan; a
            // sequential scan sorts it last. Either way it must never be reported as a match
            // with a (perfect) score.
            try (Connection admin = adminConnection();
                    Statement statement = admin.createStatement()) {
                statement.execute(
                        "INSERT INTO public.\""
                                + collection
                                + "\" (id, content, metadata) VALUES ('z', 'no vector', '{}')");
                // A metadata cell that is not a JSON object (written by another tool) is
                // returned under "value" instead of failing the read.
                statement.execute(
                        "INSERT INTO public.\""
                                + collection
                                + "\" (id, content, metadata, embedding) VALUES"
                                + " ('arr', 'array metadata', '[\"a\",\"b\"]', '[0,0,0,1,0]')");
            }
            Document arr =
                    store.get(List.of("arr"), collection, null, null, Collections.emptyMap())
                            .get(0);
            assertThat(arr.getMetadata()).containsEntry("value", List.of("a", "b"));
            try (Connection admin = adminConnection();
                    Statement statement = admin.createStatement()) {
                statement.execute("DELETE FROM public.\"" + collection + "\" WHERE id = 'arr'");
            }
            List<Document> withNull =
                    store.queryEmbedding(q, 3, collection, null, Collections.emptyMap());
            assertThat(ids(withNull)).startsWith("x", "y");
            for (Document document : withNull) {
                if ("z".equals(document.getId())) {
                    Assertions.assertNull(document.getScore());
                } else {
                    Assertions.assertNotNull(document.getScore());
                }
            }
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    /**
     * The outer re-sort of the materialized CTE must survive the planner: PostgreSQL 17+ may drop a
     * plain {@code ORDER BY distance} because it inherits the CTE's ordering, and a relaxed
     * iterative scan emits its hits slightly out of order. The query orders by {@code distance +
     * 0}, so the rows come back nearest first on every supported server.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testRelaxedIterativeScanReturnsRowsInDistanceOrder() throws Exception {
        String collection = collectionName("relaxedorder");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            assertThat(store.supportsIterativeScan()).isTrue();
            List<Document> documents = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                float[] vector =
                        new float[] {
                            (float) Math.sin(i),
                            (float) Math.cos(0.7 * i),
                            (i % 13) / 13f,
                            (i % 7) / 7f,
                            1f
                        };
                documents.add(new Document("row " + i, Map.of("k", "row"), "o" + i, vector));
            }
            store.addEmbedding(documents, collection, Collections.emptyMap());
            float[] query = new float[] {0, 0, 0, 0, 1};
            // Force the HNSW path (see testFilteredSearchOnIndexedTableUsesIterativeScan).
            PgVectorVectorStore forced = openForcedIndexStore(collection);
            try {
                // The plan of the statement the store runs, on the forced connection: the CTE
                // must be fed by the index (otherwise a sequential scan is already in order and
                // the test proves nothing) and the outer re-sort must survive the planner, which
                // is the PostgreSQL 17 regression the "+ 0" guards against.
                String plan;
                try (Connection connection = connection(forcedIndexUri());
                        PreparedStatement explain =
                                connection.prepareStatement(
                                        "EXPLAIN "
                                                + forced.searchSql(
                                                        collection,
                                                        PgVectorVectorStore.MetricType.COSINE,
                                                        false))) {
                    explain.setString(1, PgVectorVectorStore.vectorLiteral(query));
                    explain.setInt(2, 120);
                    StringBuilder text = new StringBuilder();
                    try (ResultSet rows = explain.executeQuery()) {
                        while (rows.next()) {
                            text.append(rows.getString(1)).append('\n');
                        }
                    }
                    plan = text.toString();
                }
                assertThat(plan).contains("Index Scan using").contains("CTE Scan on hits");
                assertThat(plan.lines().map(String::strip).filter(l -> l.startsWith("Sort")))
                        .as("outer re-sort of the CTE kept by the planner:\n%s", plan)
                        .isNotEmpty();
                for (String mode : List.of("relaxed_order", "strict_order")) {
                    List<Document> hits =
                            forced.queryEmbedding(
                                    query, 120, collection, null, Map.of("iterative_scan", mode));
                    assertThat(hits).as(mode).hasSize(120);
                    for (int i = 1; i < hits.size(); i++) {
                        // Cosine similarity: higher is nearer, so scores never increase.
                        assertThat(hits.get(i).getScore())
                                .as("%s: hit %d after %s", mode, i, hits.get(i - 1).getId())
                                .isLessThanOrEqualTo(hits.get(i - 1).getScore());
                    }
                }
            } finally {
                forced.close();
            }
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testFilteredSearchOnIndexedTableUsesIterativeScan() throws Exception {
        String collection = collectionName("iterscan");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            // The bundled pgvector (0.8+) supports iterative scans.
            assertThat(store.supportsIterativeScan()).isTrue();

            // Many "other" rows near the query and three "rare" rows far away: without an
            // iterative scan an index scan may post-filter its first candidates down to nothing.
            List<Document> documents = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                float[] vector = new float[] {0.01f * i, 0.02f * (i % 7), 0.03f * (i % 5), 0f, 1f};
                documents.add(new Document("other " + i, Map.of("k", "other"), "r" + i, vector));
            }
            documents.add(
                    new Document("rare 1", Map.of("k", "rare"), "t1", new float[] {1, 1, 1, 1, 0}));
            documents.add(
                    new Document("rare 2", Map.of("k", "rare"), "t2", new float[] {1, 1, 1, 0, 0}));
            documents.add(
                    new Document("rare 3", Map.of("k", "rare"), "t3", new float[] {1, 1, 0, 0, 0}));
            store.addEmbedding(documents, collection, Collections.emptyMap());

            float[] query = new float[] {0, 0, 0, 0, 1};
            // On a table this small the planner would scan sequentially, so force the HNSW index
            // path through pgjdbc's "options" startup parameter: this is the post-filtering case
            // iterative scans exist for.
            PgVectorVectorStore forced = openForcedIndexStore(collection);
            try {
                // Plain HNSW scan: only the ef_search nearest candidates are filtered, and the
                // rare rows are far away, so the search comes up short.
                List<Document> plain =
                        forced.queryEmbedding(
                                query,
                                3,
                                collection,
                                Map.of("k", "rare"),
                                Map.of("iterative_scan", "off"));
                assertThat(plain).as("iterative_scan=off").hasSizeLessThan(3);
                // The store's default (relaxed_order, SET LOCAL per search) and a strict
                // override find them all.
                assertThat(
                                ids(
                                        forced.queryEmbedding(
                                                query,
                                                3,
                                                collection,
                                                Map.of("k", "rare"),
                                                Collections.emptyMap())))
                        .as("default")
                        .containsExactlyInAnyOrder("t1", "t2", "t3");
                assertThat(
                                ids(
                                        forced.queryEmbedding(
                                                query,
                                                3,
                                                collection,
                                                Map.of("k", "rare"),
                                                Map.of("iterative_scan", "strict_order"))))
                        .as("strict_order")
                        .containsExactlyInAnyOrder("t1", "t2", "t3");
                // Unfiltered searches run with the setting too (a plain HNSW scan is capped at
                // hnsw.ef_search rows) and are unaffected by it here.
                assertThat(
                                forced.queryEmbedding(
                                        query, 3, collection, null, Collections.emptyMap()))
                        .hasSize(3);
                // A failed search must not leave the connection in an aborted transaction
                // block: the next search on the same store works.
                assertThatThrownBy(
                                () ->
                                        forced.queryEmbedding(
                                                new float[] {1, 0, 0},
                                                3,
                                                collection,
                                                null,
                                                Collections.emptyMap()))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(
                                forced.queryEmbedding(
                                        query, 3, collection, null, Collections.emptyMap()))
                        .hasSize(3);
                // The connection is back in autocommit mode: a plain write through it must be
                // visible at once from another connection.
                forced.delete(List.of("t3"), collection, null, Collections.emptyMap());
            } finally {
                forced.close();
            }
            Assertions.assertEquals(
                    2,
                    store.get(null, collection, Map.of("k", "rare"), null, Collections.emptyMap())
                            .size());
            // limit=null returns every matching row, not a bounded default.
            Assertions.assertEquals(
                    302, store.get(null, collection, null, null, Collections.emptyMap()).size());
            Assertions.assertEquals(
                    5, store.get(null, collection, null, 5, Collections.emptyMap()).size());
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testReconnectsAfterServerClosedTheConnection() throws Exception {
        String collection = collectionName("reconnect");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            store.add(
                    List.of(new Document("pgvector is a PostgreSQL extension", Map.of(), "x")),
                    collection,
                    Collections.emptyMap());
            // Kill the store's backend from the admin session (every other backend of this
            // database but our own; the tests run sequentially and close their stores).
            try (Connection admin = adminConnection();
                    Statement statement = admin.createStatement()) {
                statement.execute(
                        "SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                                + " WHERE pid <> pg_backend_pid() AND datname = current_database()"
                                + " AND backend_type = 'client backend'");
            }
            // The first call finds the dead socket and fails with a connection-level error ...
            assertThatThrownBy(
                            () ->
                                    store.get(
                                            List.of("x"),
                                            collection,
                                            null,
                                            null,
                                            Collections.emptyMap()))
                    .isInstanceOf(IOException.class);
            // ... and the next one runs on a fresh connection.
            Assertions.assertEquals(
                    1,
                    store.get(List.of("x"), collection, null, null, Collections.emptyMap()).size());
            assertThat(
                            store.queryEmbedding(
                                    new float[] {1, 0, 0, 0, 0},
                                    1,
                                    collection,
                                    null,
                                    Collections.emptyMap()))
                    .hasSize(1);
        } finally {
            dropCollectionQuietly(store, collection);
            store.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = LIVE, matches = ".+")
    void testExtraArgsCollectionDoesNotOverrideTargetCollection() throws Exception {
        String collection = collectionName("target_collection");
        String ignoredCollection = collectionName("ignored_collection");
        PgVectorVectorStore store = openStore(collection);
        try {
            store.createCollectionIfNotExists(collection, Map.of());
            List<String> ids =
                    store.add(
                            List.of(
                                    new Document(
                                            "pgvector is a PostgreSQL extension",
                                            Map.of("category", "database"),
                                            "doc1")),
                            null,
                            Map.of("collection", ignoredCollection));
            Assertions.assertEquals(List.of("doc1"), ids);
            Assertions.assertEquals(
                    1,
                    store.get(List.of("doc1"), collection, null, null, Collections.emptyMap())
                            .size());
        } finally {
            dropCollectionQuietly(store, collection);
            dropCollectionQuietly(store, ignoredCollection);
            store.close();
        }
    }

    // ---- helpers

    private static PgVectorVectorStore newStore(Map<String, Object> args) {
        return new PgVectorVectorStore(
                new ResourceDescriptor(PgVectorVectorStore.class.getName(), args), NOOP);
    }

    private static ResourceDescriptor.Builder liveDescriptor(String uri) {
        return ResourceDescriptor.Builder.newBuilder(PgVectorVectorStore.class.getName())
                .addInitialArgument("uri", uri)
                .addInitialArgument("username", envOr("PGVECTOR_USERNAME", "postgres"))
                .addInitialArgument("password", envOr("PGVECTOR_PASSWORD", "postgres"));
    }

    /** The live store descriptor over {@code collection} (5 dimensions) on {@code uri}. */
    private static ResourceDescriptor descriptor(String collection, String uri) {
        return liveDescriptor(uri)
                .addInitialArgument("embedding_model", "embeddingModel")
                .addInitialArgument("collection", collection)
                .addInitialArgument("dims", 5)
                .build();
    }

    /**
     * The live URI with pgjdbc's {@code options} startup parameter turning off sequential and
     * bitmap scans, so that a table too small for the planner to pick an index is read through its
     * HNSW index anyway: the post-filtering case iterative scans exist for.
     */
    private static String forcedIndexUri() {
        return System.getenv(LIVE)
                + (System.getenv(LIVE).contains("?") ? "&" : "?")
                + "options=-c%20enable_seqscan%3Doff%20-c%20enable_bitmapscan%3Doff";
    }

    /** A store on {@link #forcedIndexUri()} over {@code collection}. */
    private static PgVectorVectorStore openForcedIndexStore(String collection) throws Exception {
        return new PgVectorVectorStore(
                descriptor(collection, forcedIndexUri()),
                TestResourceContexts.fromGetResource(PgVectorVectorStoreTest::getResource));
    }

    private static PgVectorVectorStore openStore(String collection) throws Exception {
        PgVectorVectorStore store =
                new PgVectorVectorStore(
                        descriptor(collection, System.getenv(LIVE)),
                        TestResourceContexts.fromGetResource(PgVectorVectorStoreTest::getResource));
        store.open();
        return store;
    }

    private static void assertVectorIndex(String table, int dims, String indexType, String option)
            throws Exception {
        String name = PgVectorVectorStore.indexName(table, "embedding");
        assertThat(indexes(table)).containsEntry(name, indexType);
        try (Connection connection = adminConnection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "SELECT a.atttypmod, c.reloptions FROM pg_index i"
                                        + " JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]"
                                        + " JOIN pg_class c ON c.oid = i.indexrelid"
                                        + " WHERE i.indexrelid = ?::regclass")) {
            statement.setString(1, "public." + name);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).as("vector index on %s", table).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(dims);
                assertThat((String[]) rows.getArray(2).getArray()).containsExactly(option);
            }
        }
    }

    /**
     * Maps each index of the table to {@code <access method>/<operator class>} from the catalog.
     */
    private static Map<String, String> indexes(String table) throws Exception {
        Map<String, String> result = new HashMap<>();
        try (Connection connection = adminConnection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "SELECT ic.relname, am.amname, oc.opcname FROM pg_index i"
                                        + " JOIN pg_class c ON c.oid = i.indrelid"
                                        + " JOIN pg_class ic ON ic.oid = i.indexrelid"
                                        + " JOIN pg_am am ON am.oid = ic.relam"
                                        + " JOIN pg_opclass oc ON oc.oid = i.indclass[0]"
                                        + " WHERE c.relname = ?")) {
            statement.setString(1, table);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.put(rows.getString(1), rows.getString(2) + "/" + rows.getString(3));
                }
            }
        }
        return result;
    }

    private static Connection adminConnection() throws Exception {
        return connection(System.getenv(LIVE));
    }

    private static Connection connection(String uri) throws Exception {
        return DriverManager.getConnection(
                uri,
                envOr("PGVECTOR_USERNAME", "postgres"),
                envOr("PGVECTOR_PASSWORD", "postgres"));
    }

    /** Environment variable first, then system property, then the default (as the e2e tests). */
    private static String envOr(String key, String defaultValue) {
        String value = System.getenv(key);
        if (value == null || value.isEmpty()) {
            value = System.getProperty(key);
        }
        return value == null || value.isEmpty() ? defaultValue : value;
    }

    private static String collectionName(String prefix) {
        // Keep well under PostgreSQL's 63-character identifier limit.
        return "fa_pgvector_"
                + prefix
                + "_"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static List<String> ids(List<Document> documents) {
        return documents.stream()
                .map(Document::getId)
                .collect(java.util.stream.Collectors.toList());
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

    private static void dropCollectionQuietly(PgVectorVectorStore store, String collection) {
        try {
            store.deleteCollection(collection);
        } catch (Exception ignored) {
            // Best-effort cleanup.
        }
    }

    private static Resource getResource(String name, ResourceType type) {
        return new TestingEmbeddingModelSetup(
                Map.of(
                        "pgvector is a PostgreSQL extension",
                                new float[] {1.0f, 0.0f, 0.0f, 0.0f, 0.0f},
                        "pgvector stores dense vectors", new float[] {0.0f, 1.0f, 0.0f, 0.0f, 0.0f},
                        "Apache Flink Agents is an AI framework",
                                new float[] {0.0f, 1.0f, 0.0f, 0.0f, 0.0f}));
    }
}
