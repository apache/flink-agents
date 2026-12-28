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

package org.apache.flink.agenticstreams.plan.resource.python;

import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.vectorstores.CollectionManageableVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import pemja.core.object.PyObject;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class PythonCollectionManageableVectorStoreTest {
    @Mock private PythonResourceAdapter mockAdapter;

    @Mock private PyObject mockVectorStore;

    @Mock private ResourceDescriptor mockDescriptor;

    @Mock private ResourceContext mockGetResource;

    @Mock private PyObject mockPythonDocument;

    private PythonCollectionManageableVectorStore vectorStore;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        vectorStore = newStore(mockDescriptor);
    }

    private PythonCollectionManageableVectorStore newStore(ResourceDescriptor descriptor) {
        return new PythonCollectionManageableVectorStore(
                mockAdapter, mockVectorStore, descriptor, mockGetResource);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            mocks.close();
        }
    }

    @Test
    void testConstructor() {
        assertThat(vectorStore).isNotNull();
        assertThat(vectorStore.getPythonResource()).isEqualTo(mockVectorStore);
    }

    @Test
    void rejectsInvalidModelReferencesAtConstruction() {
        for (Object value : List.of("  ", 42)) {
            var descriptor = new ResourceDescriptor("test", Map.of("embedding_model", value));
            assertThatThrownBy(() -> newStore(descriptor))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("embedding_model");
        }
        verifyNoInteractions(mockGetResource);
    }

    @Test
    void testGetPythonResourceWithNullVectorStore() {
        PythonCollectionManageableVectorStore storeWithNull =
                new PythonCollectionManageableVectorStore(
                        mockAdapter, null, mockDescriptor, mockGetResource);

        Object result = storeWithNull.getPythonResource();

        assertThat(result).isNull();
    }

    @Test
    void readsDefaultCollectionFromPython() {
        when(mockAdapter.invoke("python_java_utils.get_default_collection", mockVectorStore))
                .thenReturn("articles");

        assertThat(vectorStore.getDefaultCollection()).isEqualTo("articles");
    }

    @Test
    void testCreateCollectionIfNotExistsWithMetadata() throws Exception {
        String collectionName = "test_collection";
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("key1", "value1");
        metadata.put("key2", "value2");
        Map<String, Object> kwargs = new HashMap<>();
        kwargs.put("metadata", metadata);

        vectorStore.createCollectionIfNotExists(collectionName, kwargs);

        verify(mockAdapter)
                .callMethod(
                        eq(mockVectorStore),
                        eq("create_collection_if_not_exists"),
                        argThat(
                                args -> {
                                    assertThat(args).containsKey("name");
                                    assertThat(args).containsKey("metadata");
                                    assertThat(args.get("name")).isEqualTo(collectionName);
                                    assertThat(args.get("metadata")).isEqualTo(metadata);
                                    return true;
                                }));
    }

    @Test
    void testCreateCollectionIfNotExistsWithEmptyKwargs() throws Exception {
        String collectionName = "test_collection";

        vectorStore.createCollectionIfNotExists(collectionName, new HashMap<>());

        verify(mockAdapter)
                .callMethod(
                        eq(mockVectorStore),
                        eq("create_collection_if_not_exists"),
                        argThat(
                                args -> {
                                    assertThat(args).containsKey("name");
                                    assertThat(args).doesNotContainKey("metadata");
                                    assertThat(args.get("name")).isEqualTo(collectionName);
                                    return true;
                                }));
    }

    @Test
    void testCreateCollectionIfNotExistsWithNullKwargs() throws Exception {
        String collectionName = "test_collection";

        vectorStore.createCollectionIfNotExists(collectionName, null);

        verify(mockAdapter)
                .callMethod(
                        eq(mockVectorStore),
                        eq("create_collection_if_not_exists"),
                        argThat(
                                args -> {
                                    assertThat(args).containsKey("name");
                                    assertThat(args).doesNotContainKey("metadata");
                                    return true;
                                }));
    }

    @Test
    void testDeleteCollection() throws Exception {
        String collectionName = "collection_to_delete";

        vectorStore.deleteCollection(collectionName);

        verify(mockAdapter)
                .callMethod(mockVectorStore, "delete_collection", Map.of("name", collectionName));
        verifyNoInteractions(mockVectorStore);
    }

    @Test
    void testAddDocuments() throws Exception {
        Document d1 = new Document("content1", Map.of("key", "value1"), "doc1");
        Document d2 = new Document("content2", Map.of("key", "value2"), "doc2");
        // Pre-computed embeddings so the Java auto-embed path is skipped (no model configured).
        d1.setEmbedding(new float[] {0.1f, 0.2f});
        d2.setEmbedding(new float[] {0.3f, 0.4f});
        List<Document> documents = Arrays.asList(d1, d2);
        String collection = "test_collection";
        Map<String, Object> extraArgs = Map.of("batch_size", 10);

        List<String> expectedIds = Arrays.asList("doc1", "doc2");

        PyObject firstPythonDocument = mock(PyObject.class);
        PyObject secondPythonDocument = mock(PyObject.class);
        when(mockAdapter.toPythonDocuments(documents))
                .thenReturn(List.of(firstPythonDocument, secondPythonDocument));
        when(mockAdapter.callMethod(eq(mockVectorStore), eq("_add_embedding"), any(Map.class)))
                .thenReturn(expectedIds);

        List<String> result = vectorStore.add(documents, collection, extraArgs);

        assertThat(result).isNotNull();
        assertThat(result).hasSize(2);
        assertThat(result).containsExactly("doc1", "doc2");

        verify(mockAdapter).toPythonDocuments(documents);
        verify(firstPythonDocument).close();
        verify(secondPythonDocument).close();
        verify(mockAdapter)
                .callMethod(
                        eq(mockVectorStore),
                        eq("_add_embedding"),
                        argThat(
                                kwargs -> {
                                    assertThat(kwargs).containsKey("documents");
                                    assertThat(kwargs).containsKey("collection_name");
                                    assertThat(kwargs).containsKey("batch_size");
                                    return true;
                                }));
    }

    @Test
    void testUpdateDocuments() throws Exception {
        Document d1 = new Document("c1", Map.of("k", "v1"), "doc1");
        Document d2 = new Document("c2", Map.of("k", "v2"), "doc2");
        // Pre-computed embeddings so the Java auto-embed path is skipped (no model configured).
        d1.setEmbedding(new float[] {0.1f, 0.2f});
        d2.setEmbedding(new float[] {0.3f, 0.4f});
        List<Document> documents = Arrays.asList(d1, d2);
        String collection = "test_collection";
        Map<String, Object> extraArgs = Map.of("batch_size", 5);

        when(mockAdapter.toPythonDocuments(documents)).thenReturn(new Object());

        vectorStore.update(documents, collection, extraArgs);

        verify(mockAdapter).toPythonDocuments(documents);
        verify(mockAdapter)
                .callMethod(
                        eq(mockVectorStore),
                        eq("_update_embedding"),
                        argThat(
                                kwargs -> {
                                    assertThat(kwargs).containsKey("documents");
                                    assertThat(kwargs).containsKey("collection_name");
                                    assertThat(kwargs).containsKey("batch_size");
                                    return true;
                                }));
    }

    @Test
    void testEmptyIdsSkipPythonStore() throws Exception {
        Map<String, Object> filters = Map.of("user_id", "u1");

        assertThat(vectorStore.getByIds(List.of())).isEmpty();
        assertThat(vectorStore.get(List.of(), "docs", filters, 1, Map.of())).isEmpty();
        vectorStore.deleteByIds(List.of());
        vectorStore.delete(List.of(), "docs", filters, Map.of());

        verifyNoInteractions(mockAdapter);
    }

    @Test
    void testGetByFiltersForwardsDefaultAndExplicitLimits() throws Exception {
        Map<String, Object> filters = Map.of("user_id", "u1");
        when(mockAdapter.callMethod(eq(mockVectorStore), eq("get"), any())).thenReturn(List.of());

        vectorStore.getByFilters(filters);
        vectorStore.getByFilters(filters, 20);

        verify(mockAdapter)
                .callMethod(mockVectorStore, "get", Map.of("filters", filters, "limit", 100));
        verify(mockAdapter)
                .callMethod(mockVectorStore, "get", Map.of("filters", filters, "limit", 20));
    }

    @Test
    void testNullIdsForwardFilters() throws Exception {
        Map<String, Object> filters = Map.of("user_id", "u1");
        Map<String, Object> kwargs = Map.of("filters", filters);
        when(mockAdapter.callMethod(mockVectorStore, "get", kwargs)).thenReturn(List.of());

        vectorStore.get(null, null, filters, null, Map.of());
        vectorStore.deleteByFilters(filters);

        verify(mockAdapter).callMethod(mockVectorStore, "get", kwargs);
        verify(mockAdapter).callMethod(mockVectorStore, "delete", kwargs);
    }

    @Test
    void testGetByIdsIgnoresFiltersAndLimit() throws Exception {
        List<String> ids = Arrays.asList("doc1", "doc2");
        String collection = "test_collection";
        Map<String, Object> filters = Map.of("user_id", "u1");
        Map<String, Object> extraArgs = Map.of("filters", filters, "limit", 1, "offset", 0);

        List<Document> expectedDocuments =
                Arrays.asList(
                        new Document("content1", Map.of(), "doc1"),
                        new Document("content2", Map.of(), "doc2"));

        when(mockAdapter.callMethod(eq(mockVectorStore), eq("get"), any(Map.class)))
                .thenReturn(Arrays.asList(mockPythonDocument, mockPythonDocument));
        when(mockAdapter.fromPythonDocuments(any())).thenReturn(expectedDocuments);

        List<Document> result = vectorStore.get(ids, collection, filters, 1, extraArgs);

        assertThat(result).isNotNull();
        assertThat(result).hasSize(2);
        verify(mockPythonDocument).close();

        verify(mockAdapter)
                .callMethod(
                        mockVectorStore,
                        "get",
                        Map.of("ids", ids, "collection_name", collection, "offset", 0));
    }

    @Test
    void testDeleteByIdsIgnoresFilters() throws Exception {
        List<String> ids = Arrays.asList("doc1", "doc2");
        String collection = "test_collection";
        Map<String, Object> filters = Map.of("category", "stale");
        vectorStore.delete(ids, collection, filters, Map.of());

        verify(mockAdapter)
                .callMethod(
                        mockVectorStore,
                        "delete",
                        Map.of("ids", ids, "collection_name", collection));
    }

    @Test
    void testInheritanceFromPythonVectorStore() {
        assertThat(vectorStore).isInstanceOf(PythonVectorStore.class);
    }

    @Test
    void testImplementsCollectionManageableVectorStore() {
        assertThat(vectorStore).isInstanceOf(CollectionManageableVectorStore.class);
    }

    @Test
    void testImplementsPythonResourceWrapper() {
        assertThat(vectorStore)
                .isInstanceOf(
                        org.apache.flink.agenticstreams.plan.resource.python.PythonResourceWrapper
                                .class);
    }
}
