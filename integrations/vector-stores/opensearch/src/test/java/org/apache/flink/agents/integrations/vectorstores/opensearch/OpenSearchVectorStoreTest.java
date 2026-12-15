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

package org.apache.flink.agents.integrations.vectorstores.opensearch;

import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.vectorstores.BaseVectorStore;
import org.apache.flink.agents.api.vectorstores.CollectionManageableVectorStore;
import org.apache.flink.agents.api.vectorstores.Document;
import org.apache.flink.agents.api.vectorstores.VectorStoreQuery;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.apache.ApacheHttpClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link OpenSearchVectorStore}.
 *
 * <p>Integration tests require an OpenSearch Serverless collection or domain. Set
 * OPENSEARCH_ENDPOINT environment variable to run.
 */
public class OpenSearchVectorStoreTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    @Test
    @DisplayName("Constructor creates store with IAM auth")
    void testConstructorIamAuth() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(OpenSearchVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument(
                                "endpoint", "https://example.aoss.us-east-1.amazonaws.com")
                        .addInitialArgument("index", "test-index")
                        .addInitialArgument("region", "us-east-1")
                        .addInitialArgument("service_type", "serverless")
                        .addInitialArgument("auth", "iam")
                        .build();
        OpenSearchVectorStore store = new OpenSearchVectorStore(desc, NOOP);
        assertThat(store).isInstanceOf(BaseVectorStore.class);
        assertThat(store).isInstanceOf(CollectionManageableVectorStore.class);
    }

    @Test
    @DisplayName("Constructor creates store with basic auth")
    void testConstructorBasicAuth() {
        assertThat(createBasicAuthStore()).isInstanceOf(BaseVectorStore.class);
    }

    private static OpenSearchVectorStore createBasicAuthStore() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(OpenSearchVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument("endpoint", "https://opensearch.invalid")
                        .addInitialArgument("index", "test-index")
                        .addInitialArgument("region", "us-east-1")
                        .addInitialArgument("service_type", "domain")
                        .addInitialArgument("auth", "basic")
                        .addInitialArgument("username", "admin")
                        .addInitialArgument("password", "password")
                        .build();
        return new OpenSearchVectorStore(desc, NOOP);
    }

    @Test
    @DisplayName("Empty IDs skip reads and deletes even with filters")
    void testEmptyIdsSkipOpenSearch() throws Exception {
        SdkHttpClient client = Mockito.mock(SdkHttpClient.class);
        Mockito.when(client.prepareRequest(Mockito.any()))
                .thenAnswer(inv -> Assertions.fail("Unexpected OpenSearch request for empty IDs"));
        OpenSearchVectorStore store;
        try (var factory = Mockito.mockStatic(ApacheHttpClient.class)) {
            factory.when(ApacheHttpClient::create).thenReturn(client);
            store = createBasicAuthStore();
        }

        try {
            Map<String, Object> filters = Map.of("src", "web");
            Assertions.assertAll(
                    () -> assertThat(store.getByIds(List.of())).isEmpty(),
                    () -> assertThat(store.get(List.of(), "docs", filters, 1, Map.of())).isEmpty(),
                    () -> store.deleteByIds(List.of()),
                    () -> store.delete(List.of(), "docs", filters, Map.of()));
        } finally {
            store.close();
        }
    }

    @Test
    @DisplayName("Constructor with custom max_bulk_mb")
    void testConstructorCustomBulkSize() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(OpenSearchVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument(
                                "endpoint", "https://example.aoss.us-east-1.amazonaws.com")
                        .addInitialArgument("index", "test-index")
                        .addInitialArgument("max_bulk_mb", 10)
                        .build();
        OpenSearchVectorStore store = new OpenSearchVectorStore(desc, NOOP);
        assertThat(store.getStoreKwargs()).containsEntry("index", "test-index");
    }

    @Test
    @DisplayName("Basic auth requires username and password")
    void testBasicAuthRequiresCredentials() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(OpenSearchVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument("endpoint", "https://example.com")
                        .addInitialArgument("index", "test")
                        .addInitialArgument("auth", "basic")
                        .build();
        Assertions.assertThrows(
                IllegalArgumentException.class, () -> new OpenSearchVectorStore(desc, NOOP));
    }

    // --- Integration tests (require real OpenSearch) ---

    private static BaseVectorStore store;

    private static Resource getResource(String name, ResourceType type) {
        BaseEmbeddingModelSetup emb = Mockito.mock(BaseEmbeddingModelSetup.class);
        Mockito.when(emb.embed("OpenSearch is a search engine"))
                .thenReturn(
                        new EmbeddingResult<>(new float[] {0.2f, 0.3f, 0.4f, 0.5f, 0.6f}, null));
        Mockito.when(emb.embed("Flink Agents is an AI framework"))
                .thenReturn(
                        new EmbeddingResult<>(new float[] {0.1f, 0.2f, 0.3f, 0.4f, 0.5f}, null));
        Mockito.when(emb.embed("search engine"))
                .thenReturn(
                        new EmbeddingResult<>(new float[] {0.2f, 0.3f, 0.4f, 0.5f, 0.6f}, null));
        Mockito.when(emb.embed(Mockito.anyList()))
                .thenAnswer(
                        inv -> {
                            List<TextBlock> texts = inv.getArgument(0);
                            List<float[]> result = new ArrayList<>();
                            for (TextBlock t : texts) {
                                result.add(emb.embed(t.getText()).getEmbeddings());
                            }
                            return new EmbeddingResult<>(result, null);
                        });
        return emb;
    }

    @BeforeAll
    static void initialize() {
        String endpoint = System.getenv("OPENSEARCH_ENDPOINT");
        if (endpoint == null) return;
        String auth = System.getenv().getOrDefault("OPENSEARCH_AUTH", "iam");
        ResourceDescriptor.Builder builder =
                ResourceDescriptor.Builder.newBuilder(OpenSearchVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument("endpoint", endpoint)
                        .addInitialArgument("index", "test-opensearch")
                        .addInitialArgument("dims", 5)
                        .addInitialArgument(
                                "region", System.getenv().getOrDefault("AWS_REGION", "us-east-1"))
                        .addInitialArgument(
                                "service_type",
                                System.getenv()
                                        .getOrDefault("OPENSEARCH_SERVICE_TYPE", "serverless"))
                        .addInitialArgument("auth", auth);
        if ("basic".equals(auth)) {
            builder.addInitialArgument("username", System.getenv("OPENSEARCH_USERNAME"));
            builder.addInitialArgument("password", System.getenv("OPENSEARCH_PASSWORD"));
        }
        store =
                new OpenSearchVectorStore(
                        builder.build(),
                        TestResourceContexts.fromGetResource(
                                OpenSearchVectorStoreTest::getResource));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENSEARCH_ENDPOINT", matches = ".+")
    @DisplayName("Collection management: create, delete")
    void testCollectionManagement() throws Exception {
        CollectionManageableVectorStore vs = (CollectionManageableVectorStore) store;
        String name = "test_collection";
        // OpenSearch backend ignores any metadata in kwargs (no native index-metadata support).
        vs.createCollectionIfNotExists(name, Map.of());

        // Collection (index) is created and empty.
        List<Document> empty = store.get(null, name, null, null, Collections.emptyMap());
        Assertions.assertTrue(empty.isEmpty());

        vs.deleteCollection(name);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENSEARCH_ENDPOINT", matches = ".+")
    @DisplayName("Document management: add, get, delete")
    void testDocumentManagement() throws Exception {
        String name = "test_docs";
        ((CollectionManageableVectorStore) store).createCollectionIfNotExists(name, Map.of());

        List<Document> docs = new ArrayList<>();
        docs.add(new Document("OpenSearch is a search engine", Map.of("src", "test"), "doc1"));
        docs.add(new Document("Flink Agents is an AI framework", Map.of("src", "test"), "doc2"));
        store.add(docs, name, Collections.emptyMap());
        Thread.sleep(1000);

        List<Document> all = store.get(null, name, null, null, Collections.emptyMap());
        Assertions.assertEquals(2, all.size());

        store.delete(Collections.singletonList("doc1"), name, null, Collections.emptyMap());
        Thread.sleep(1000);
        List<Document> remaining = store.get(null, name, null, null, Collections.emptyMap());
        Assertions.assertEquals(1, remaining.size());

        ((CollectionManageableVectorStore) store).deleteCollection(name);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENSEARCH_ENDPOINT", matches = ".+")
    @DisplayName("Query with filter_query restricts results")
    void testQueryWithFilter() throws Exception {
        String name = "test_filter";
        ((CollectionManageableVectorStore) store).createCollectionIfNotExists(name, Map.of());

        List<Document> docs = new ArrayList<>();
        docs.add(new Document("OpenSearch is a search engine", Map.of("src", "web"), "f1"));
        docs.add(new Document("Flink Agents is an AI framework", Map.of("src", "code"), "f2"));
        store.add(docs, name, Collections.emptyMap());
        Thread.sleep(1000);

        // Query with filter: only src=web
        VectorStoreQuery q =
                new VectorStoreQuery(
                        "search engine",
                        5,
                        name,
                        Map.of("filter_query", "{\"term\":{\"metadata.src.keyword\":\"web\"}}"));
        List<Document> results = store.query(q).getDocuments();
        Assertions.assertFalse(results.isEmpty());
        Assertions.assertTrue(
                results.stream().allMatch(d -> "web".equals(d.getMetadata().get("src"))));

        ((CollectionManageableVectorStore) store).deleteCollection(name);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENSEARCH_ENDPOINT", matches = ".+")
    @DisplayName("Filters DSL: get and queryEmbedding restrict by metadata")
    void testFiltersDsl() throws Exception {
        // Verify the unified equality-only filters DSL gets translated into bool/must term
        // clauses against metadata.<key>.keyword on both get() and queryEmbedding().
        String name = "test_filters_dsl";
        ((CollectionManageableVectorStore) store).createCollectionIfNotExists(name, Map.of());

        store.add(
                List.of(
                        new Document(
                                "OpenSearch is a search engine",
                                Map.of("user_id", "alice"),
                                "doc_alice"),
                        new Document(
                                "Flink Agents is an AI framework",
                                Map.of("user_id", "bob"),
                                "doc_bob")),
                name,
                Collections.emptyMap());
        Thread.sleep(1000);

        List<Document> aliceOnly =
                store.get(null, name, Map.of("user_id", "alice"), null, Collections.emptyMap());
        Assertions.assertEquals(1, aliceOnly.size());
        Assertions.assertEquals("doc_alice", aliceOnly.get(0).getId());

        // queryEmbedding with the same filter should restrict KNN candidates to alice.
        List<Document> aliceQueried =
                store.queryEmbedding(
                        new float[] {0.2f, 0.3f, 0.4f, 0.5f, 0.6f},
                        5,
                        name,
                        Map.of("user_id", "alice"),
                        Collections.emptyMap());
        Assertions.assertFalse(aliceQueried.isEmpty());
        Assertions.assertTrue(aliceQueried.stream().allMatch(d -> "doc_alice".equals(d.getId())));

        ((CollectionManageableVectorStore) store).deleteCollection(name);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENSEARCH_ENDPOINT", matches = ".+")
    @DisplayName("update overwrites the existing document in place")
    void testUpdateOverwritesExistingDocument() throws Exception {
        // OpenSearch bulk index is upsert by id; update should rewrite the doc in place.
        String name = "test_update";
        ((CollectionManageableVectorStore) store).createCollectionIfNotExists(name, Map.of());

        store.add(
                List.of(
                        new Document(
                                "OpenSearch is a search engine",
                                Map.of("category", "search"),
                                "doc1")),
                name,
                Collections.emptyMap());
        Thread.sleep(1000);

        store.update(
                List.of(
                        new Document(
                                "Flink Agents is an AI framework",
                                Map.of("category", "ai"),
                                "doc1")),
                name,
                Collections.emptyMap());
        Thread.sleep(1000);

        List<Document> after = store.get(List.of("doc1"), name, null, null, Collections.emptyMap());
        Assertions.assertEquals(1, after.size());
        Assertions.assertEquals("Flink Agents is an AI framework", after.get(0).getContent());
        Assertions.assertEquals("ai", after.get(0).getMetadata().get("category"));

        ((CollectionManageableVectorStore) store).deleteCollection(name);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENSEARCH_ENDPOINT", matches = ".+")
    @DisplayName("queryEmbedding populates Document.score")
    void testQueryEmbeddingPopulatesScore() throws Exception {
        String name = "test_score";
        ((CollectionManageableVectorStore) store).createCollectionIfNotExists(name, Map.of());

        float[] query = {0.2f, 0.3f, 0.4f, 0.5f, 0.6f};
        store.addEmbedding(
                List.of(
                        new Document(
                                "OpenSearch is a search engine",
                                Map.of("src", "test"),
                                "doc1",
                                query),
                        new Document(
                                "Flink Agents is an AI framework",
                                Map.of("src", "test"),
                                "doc2",
                                new float[] {0.1f, 0.2f, 0.3f, 0.4f, 0.5f})),
                name,
                Collections.emptyMap());
        Thread.sleep(1000);

        List<Document> hits = store.queryEmbedding(query, 5, name, null, Collections.emptyMap());
        Assertions.assertFalse(hits.isEmpty());
        Assertions.assertTrue(
                hits.stream().allMatch(d -> d.getScore() != null),
                "Every KNN hit should carry an OpenSearch _score");

        List<Document> byId = store.get(List.of(hits.get(0).getId()), name, null, null, Map.of());
        assertThat(byId).extracting(Document::getScore).containsExactly((Float) null);

        ((CollectionManageableVectorStore) store).deleteCollection(name);
    }
}
