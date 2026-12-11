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

package org.apache.flink.agents.integrations.vectorstores.s3vectors;

import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.vectorstores.BaseVectorStore;
import org.apache.flink.agents.api.vectorstores.Document;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;
import software.amazon.awssdk.services.s3vectors.model.QueryOutputVector;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsResponse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Tests for {@link S3VectorsVectorStore}.
 *
 * <p>Integration tests require an S3 Vectors bucket and index. Set S3V_BUCKET env var to run.
 */
public class S3VectorsVectorStoreTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    @Test
    @DisplayName("Constructor creates store")
    void testConstructor() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(S3VectorsVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument("vector_bucket", "my-bucket")
                        .addInitialArgument("vector_index", "my-index")
                        .addInitialArgument("region", "us-east-1")
                        .build();
        S3VectorsVectorStore store = new S3VectorsVectorStore(desc, NOOP);
        assertThat(store).isInstanceOf(BaseVectorStore.class);
    }

    @Test
    @DisplayName("getStoreKwargs returns bucket and index")
    void testStoreKwargs() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(S3VectorsVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument("vector_bucket", "test-bucket")
                        .addInitialArgument("vector_index", "test-index")
                        .build();
        S3VectorsVectorStore store = new S3VectorsVectorStore(desc, NOOP);
        Map<String, Object> kwargs = store.getStoreKwargs();
        assertThat(kwargs).containsEntry("vector_bucket", "test-bucket");
        assertThat(kwargs).containsEntry("vector_index", "test-index");
    }

    @ParameterizedTest
    @CsvSource({"cosine, 0.5", "euclidean, 0.6666667", "unknown,", ","})
    void testScoresUseQueryResponseMetric(String metric, Float expectedScore) {
        QueryVectorsResponse response =
                QueryVectorsResponse.builder()
                        .distanceMetric(metric)
                        .vectors(
                                QueryOutputVector.builder().key("scored").distance(0.5f).build(),
                                QueryOutputVector.builder().key("unscored").build())
                        .build();

        assertThat(S3VectorsVectorStore.documentsFromQueryResponse(response))
                .extracting(Document::getScore)
                .containsExactly(expectedScore, null);
    }

    // --- Integration tests (require real S3 Vectors bucket) ---

    private static BaseVectorStore store;

    private static Resource getResource(String name, ResourceType type) {
        BaseEmbeddingModelSetup emb = Mockito.mock(BaseEmbeddingModelSetup.class);
        Mockito.when(emb.embed("Test document one"))
                .thenReturn(
                        new EmbeddingResult<>(new float[] {0.1f, 0.2f, 0.3f, 0.4f, 0.5f}, null));
        Mockito.when(emb.embed("Test document two"))
                .thenReturn(
                        new EmbeddingResult<>(new float[] {0.5f, 0.4f, 0.3f, 0.2f, 0.1f}, null));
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
        String bucket = System.getenv("S3V_BUCKET");
        if (bucket == null) return;
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(S3VectorsVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument("vector_bucket", bucket)
                        .addInitialArgument(
                                "vector_index",
                                System.getenv().getOrDefault("S3V_INDEX", "test-index"))
                        .addInitialArgument(
                                "region", System.getenv().getOrDefault("AWS_REGION", "us-east-1"))
                        .build();
        store =
                new S3VectorsVectorStore(
                        desc,
                        TestResourceContexts.fromGetResource(
                                S3VectorsVectorStoreTest::getResource));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3V_BUCKET", matches = ".+")
    @DisplayName("Document add and get")
    void testDocumentAddAndGet() throws Exception {
        List<Document> docs = new ArrayList<>();
        docs.add(new Document("Test document one", Map.of("src", "test"), "s3v-doc1"));
        docs.add(new Document("Test document two", Map.of("src", "test"), "s3v-doc2"));
        store.add(docs, null, Collections.emptyMap());

        List<Document> retrieved =
                store.get(
                        List.of("s3v-doc1", "s3v-doc2"), null, null, null, Collections.emptyMap());
        Assertions.assertEquals(2, retrieved.size());

        store.delete(List.of("s3v-doc1", "s3v-doc2"), null, null, Collections.emptyMap());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3V_BUCKET", matches = ".+")
    @DisplayName("queryEmbedding with filters restricts to matching metadata")
    void testQueryEmbeddingWithFilters() throws Exception {
        // The S3 Vectors SDK accepts a metadata equality filter directly; verify the unified
        // filters DSL routes through it.
        List<Document> docs =
                List.of(
                        new Document(
                                "Test document one", Map.of("user_id", "alice"), "s3v-flt-alice"),
                        new Document("Test document two", Map.of("user_id", "bob"), "s3v-flt-bob"));
        store.add(docs, null, Collections.emptyMap());

        List<Document> hits =
                store.queryEmbedding(
                        new float[] {0.1f, 0.2f, 0.3f, 0.4f, 0.5f},
                        5,
                        null,
                        Map.of("user_id", "alice"),
                        Collections.emptyMap());
        Assertions.assertFalse(hits.isEmpty());
        Assertions.assertTrue(
                hits.stream().allMatch(d -> "alice".equals(d.getMetadata().get("user_id"))));

        store.delete(List.of("s3v-flt-alice", "s3v-flt-bob"), null, null, Collections.emptyMap());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3V_BUCKET", matches = ".+")
    @DisplayName("update overwrites the existing vector in place")
    void testUpdateOverwritesExistingVector() throws Exception {
        // PutVectors is upsert-by-key, so update should replace the existing vector at the
        // same id with the new content/metadata.
        store.add(
                List.of(new Document("Test document one", Map.of("v", "1"), "s3v-upd")),
                null,
                Collections.emptyMap());

        store.update(
                List.of(new Document("Test document two", Map.of("v", "2"), "s3v-upd")),
                null,
                Collections.emptyMap());

        List<Document> after =
                store.get(List.of("s3v-upd"), null, null, null, Collections.emptyMap());
        Assertions.assertEquals(1, after.size());
        Assertions.assertEquals("2", after.get(0).getMetadata().get("v"));

        store.delete(List.of("s3v-upd"), null, null, Collections.emptyMap());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3V_BUCKET", matches = ".+")
    @DisplayName("queryEmbedding populates Document.score; get leaves it null")
    void testQueryEmbeddingPopulatesScore() throws Exception {
        float[] query = {0.1f, 0.2f, 0.3f, 0.4f, 0.5f};
        store.addEmbedding(
                List.of(
                        new Document(
                                "Test document one",
                                Map.of("src", "score-test"),
                                "s3v-score",
                                query)),
                null,
                Collections.emptyMap());

        List<Document> hits =
                store.queryEmbedding(
                        query, 5, null, Map.of("src", "score-test"), Collections.emptyMap());
        assertThat(hits).extracting(Document::getId).containsExactly("s3v-score");
        assertThat(hits.get(0).getScore()).isCloseTo(1.0f, within(1e-5f));

        // GetVectors carries no relevance score.
        List<Document> byId =
                store.get(List.of("s3v-score"), null, null, null, Collections.emptyMap());
        Assertions.assertEquals(1, byId.size());
        Assertions.assertNull(byId.get(0).getScore());

        store.delete(List.of("s3v-score"), null, null, Collections.emptyMap());
    }
}
