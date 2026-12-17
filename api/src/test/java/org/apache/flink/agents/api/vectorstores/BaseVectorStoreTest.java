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

package org.apache.flink.agents.api.vectorstores;

import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** Tests automatic embedding and per-call options in the vector store base class. */
class BaseVectorStoreTest {
    private final BaseEmbeddingModelSetup model = mock(BaseEmbeddingModelSetup.class);
    private BaseVectorStore store;

    @BeforeEach
    void openStore() throws Exception {
        store =
                mock(
                        BaseVectorStore.class,
                        withSettings()
                                .useConstructor(
                                        new ResourceDescriptor(
                                                "test", Map.of("embedding_model", "model")),
                                        TestResourceContexts.fromGetResource((name, type) -> model))
                                .defaultAnswer(CALLS_REAL_METHODS));
        store.open();
    }

    @Test
    void writesApplyOverridesToACopyOfImmutableDefaults() throws Exception {
        when(store.getStoreKwargs()).thenReturn(Map.of("index", "docs", "refresh", false));
        List<Document> documents = List.of(new Document("first", Map.of(), "1", new float[] {1}));

        store.add(documents, null, Map.of("refresh", true));
        store.update(documents, null, Map.of("refresh", true));

        Map<String, Object> expected = Map.of("index", "docs", "refresh", true);
        verify(store).addEmbedding(documents, null, expected);
        verify(store).updateEmbedding(documents, null, expected);
    }

    @Test
    void queryOverridesDoNotLeakIntoTheNextQuery() {
        Map<String, Object> defaults = new HashMap<>(Map.of("metric", "L2"));
        when(store.getStoreKwargs()).thenReturn(defaults);
        float[] vector = {1};
        when(model.embed("first")).thenReturn(new EmbeddingResult<>(vector, null));
        when(model.embed("second")).thenReturn(new EmbeddingResult<>(vector, null));

        store.query(new VectorStoreQuery("first", 1, null, Map.of("metric", "IP")));
        store.query(new VectorStoreQuery("second", 2));

        verify(store).queryEmbedding(vector, 1, null, null, Map.of("metric", "IP"));
        verify(store).queryEmbedding(vector, 2, null, null, Map.of("metric", "L2"));
        assertThat(defaults).containsExactlyEntriesOf(Map.of("metric", "L2"));
    }

    @Test
    void addEmbedsOnlyMissingVectorsInOrder() throws Exception {
        float[] existing = {2};
        List<Document> documents =
                List.of(
                        new Document("first", Map.of(), "1"),
                        new Document("second", Map.of(), "2", existing),
                        new Document("third", Map.of(), "3"));
        List<TextBlock> texts = List.of(new TextBlock("first"), new TextBlock("third"));
        when(model.embed(texts))
                .thenReturn(new EmbeddingResult<>(List.of(new float[] {1}, new float[] {3}), null));

        store.add(documents, null, Map.of());

        verify(model).embed(texts);
        verify(store).addEmbedding(documents, null, Map.of());
        assertThat(documents.get(0).getEmbedding()).containsExactly(1f);
        assertThat(documents.get(1).getEmbedding()).isSameAs(existing);
        assertThat(documents.get(2).getEmbedding()).containsExactly(3f);

        store.update(documents, null, Map.of());
        verifyNoMoreInteractions(model);
    }

    @Test
    void updateEmbedsEvenASingleMissingVectorAsABatch() throws Exception {
        Document doc = new Document("updated", Map.of(), "1");
        List<TextBlock> texts = List.of(new TextBlock("updated"));
        when(model.embed(texts)).thenReturn(new EmbeddingResult<>(List.of(new float[] {4}), null));

        store.update(List.of(doc), null, Map.of());

        verify(model).embed(texts);
        verify(store).updateEmbedding(List.of(doc), null, Map.of());
        assertThat(doc.getEmbedding()).containsExactly(4f);
    }

    @Test
    void rejectsWrongVectorCountBeforeModifyingOrWritingDocuments() throws Exception {
        List<Document> documents =
                List.of(
                        new Document("first", Map.of(), "1"),
                        new Document("second", Map.of(), "2"));
        when(model.embed(anyList()))
                .thenReturn(new EmbeddingResult<>(List.of(new float[] {1}), null));

        assertThatThrownBy(() -> store.add(documents, null, Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Expected 2 embedding vectors, got 1");
        assertThat(documents).allMatch(doc -> doc.getEmbedding() == null);
        verify(store, never()).addEmbedding(any(), any(), any());
    }
}
