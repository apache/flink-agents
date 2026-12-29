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

package org.apache.flink.agenticstreams.api.vectorstores;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Base abstract class for vector store. Provides vector store functionality that integrates
 * embedding models for text-based semantic search. Handles both connection management and embedding
 * generation internally.
 *
 * <h2>Filter DSL</h2>
 *
 * Every vector store operation that takes {@code filters} accepts the same unified dialect. The
 * dialect intentionally covers only the subset that every supported backend can honour — equality
 * matching — so callers writing to {@code BaseVectorStore} never have to know which native
 * operators a given store supports.
 *
 * <p>Grammar (values must be JSON-compatible scalars):
 *
 * <pre>{@code
 * // Equality — "field equals value":
 * Map.of("field", value)
 *
 * // Multiple top-level keys are implicitly AND-ed:
 * Map.of("user_id", "u1", "run_id", "r1")
 * }</pre>
 *
 * {@code null} means "no filter". Richer operators (ranges, set membership, OR, NOT, etc.) are
 * deliberately out of scope here because most vector-store backends do not support them uniformly.
 * Callers who need backend-specific filters should pass them through {@code extraArgs} (e.g.
 * ChromaDB's {@code where} dict); implementations that receive an unsupported operator via {@code
 * filters} should throw {@link UnsupportedOperationException}.
 */
@Stable(since = ApiVersions.V1_0_0)
public abstract class BaseVectorStore extends Resource {

    /**
     * Name of the embedding model resource to use. May be {@code null} when callers always provide
     * pre-computed vectors.
     */
    private final @Nullable String embeddingModelName;

    /**
     * The embedding model resolved from {@link #embeddingModelName} during {@link #open()}, or
     * {@code null} when no embedding model is configured.
     */
    private @Nullable BaseEmbeddingModelSetup embeddingModel;

    public BaseVectorStore(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                BaseVectorStoreConfiguration.extractCommonConfiguration(
                        descriptor.getInitialArguments()),
                resourceContext);
    }

    /** Use the provider's parsed options and resolve the embedding model during {@link #open()}. */
    @Experimental(since = ApiVersions.V1_0_0)
    protected BaseVectorStore(
            BaseVectorStoreConfiguration configuration, ResourceContext resourceContext) {
        this.resourceContext = resourceContext;
        this.embeddingModelName = configuration.get(BaseVectorStoreConfiguration.EMBEDDING_MODEL);
    }

    /** Returns the model resolved by this store, or null when no model is configured. */
    @Internal
    public @Nullable BaseEmbeddingModelSetup getEmbeddingModel() {
        return embeddingModel;
    }

    /**
     * Trigger construction for resource objects.
     *
     * <p>Currently, in cross-language invocation scenarios, constructing resource object within an
     * async thread may encounter issues. We resolved this issue by moving the construction of the
     * resources object out of the method to be async executed and invoking it in the main thread.
     */
    @Override
    public void open() throws Exception {
        if (this.embeddingModelName != null) {
            this.embeddingModel =
                    (BaseEmbeddingModelSetup)
                            this.resourceContext.getResource(
                                    this.embeddingModelName, ResourceType.EMBEDDING_MODEL);
        }
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.VECTOR_STORE;
    }

    /**
     * Returns the store defaults. The map may be shared or immutable. Each add, update, or query
     * applies its overrides to a copy.
     */
    public abstract Map<String, Object> getStoreKwargs();

    private Map<String, Object> mergeStoreKwargs(Map<String, Object> overrides) {
        Map<String, Object> merged = new HashMap<>(getStoreKwargs());
        merged.putAll(overrides);
        return merged;
    }

    /**
     * Add documents to vector store.
     *
     * <p>Generates missing embeddings in one batch. Implementations may generate IDs for documents
     * that don't have one.
     *
     * @param documents The documents to be added.
     * @param collection The name of the collection to add to. If is null, will add documents to the
     *     default collection.
     * @param extraArgs The vector store specific arguments.
     * @return The IDs of the documents added.
     */
    public List<String> add(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        ensureEmbeddings(documents);

        return addEmbedding(documents, collection, mergeStoreKwargs(extraArgs));
    }

    /**
     * Update existing documents in the vector store.
     *
     * <p>Each document must have an ID. Generates missing embeddings in one batch.
     *
     * @param documents Document(s) carrying {@code id} + the new content / metadata / embedding.
     * @param collection Target collection. If null, use the default collection.
     * @param extraArgs Vector store specific parameters.
     */
    public void update(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        if (documents == null || documents.isEmpty()) {
            throw new IllegalArgumentException("`documents` must be non-empty.");
        }
        for (Document doc : documents) {
            if (doc.getId() == null) {
                throw new IllegalArgumentException(
                        "Every document passed to `update` must have `id` set.");
            }
        }
        ensureEmbeddings(documents);

        updateEmbedding(documents, collection, mergeStoreKwargs(extraArgs));
    }

    /**
     * Performs vector search using structured query object. Converts text query to embeddings and
     * returns structured query result.
     *
     * @param query VectorStoreQuery object containing query parameters
     * @return VectorStoreQueryResult containing the retrieved documents
     */
    public VectorStoreQueryResult query(VectorStoreQuery query) {
        final float[] queryEmbedding =
                requireEmbeddingModel().embed(query.getQueryText()).getEmbeddings();

        final List<Document> documents =
                this.queryEmbedding(
                        queryEmbedding,
                        query.getLimit(),
                        query.getCollection(),
                        query.getFilters(),
                        mergeStoreKwargs(query.getExtraArgs()));

        return new VectorStoreQueryResult(documents);
    }

    /**
     * Retrieve documents from the vector store.
     *
     * <p>When {@code ids} is non-null, ignore {@code filters} and {@code limit}.
     *
     * @param ids Document IDs to retrieve. An empty list returns no documents. Pass {@code null} to
     *     apply {@code filters} and {@code limit}.
     * @param collection The name of the collection to be retrieved. If is null, retrieve the
     *     default collection.
     * @param filters Metadata filter in the unified DSL (see class Javadoc); {@code null} = no
     *     filter.
     * @param limit Maximum number of documents to return. A {@code null} limit leaves the choice of
     *     limit to the provider, which may return all matches.
     * @param extraArgs Additional arguments.
     * @return List of documents retrieved.
     */
    public abstract List<Document> get(
            @Nullable List<String> ids,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            @Nullable Integer limit,
            Map<String, Object> extraArgs)
            throws IOException;

    /**
     * Convenience overload: get by ids from the default collection.
     *
     * <p>Named {@code getByIds} rather than overloading {@code get} so that the cross-language
     * Python bridge sees a single {@code get} method on the Java side: Pemja's multi-overload
     * matcher cannot dispatch to a method when any argument is Python {@code None}.
     */
    public final List<Document> getByIds(List<String> ids) throws IOException {
        return get(ids, null, null, null, Map.of());
    }

    /** Convenience overload: get by ids from a specific collection. */
    public final List<Document> getByIds(List<String> ids, String collection) throws IOException {
        return get(ids, collection, null, null, Map.of());
    }

    /**
     * Retrieve up to 100 matching documents from the default collection. Use {@link
     * #getByFilters(Map, int)} to specify a different limit.
     */
    public final List<Document> getByFilters(Map<String, Object> filters) throws IOException {
        return getByFilters(filters, 100);
    }

    /** Convenience overload: get by filters with an explicit row limit. */
    public final List<Document> getByFilters(Map<String, Object> filters, int limit)
            throws IOException {
        return get(null, null, filters, limit, Map.of());
    }

    /**
     * Delete documents in the vector store.
     *
     * <p>When {@code ids} is non-null, ignore {@code filters}.
     *
     * @param ids Document IDs to delete. An empty list deletes nothing. Pass {@code null} to apply
     *     {@code filters}.
     * @param collection The name of the collection the documents belong to. If is null, use the
     *     default collection.
     * @param filters Metadata filter in the unified DSL (see class Javadoc); {@code null} = no
     *     filter.
     * @param extraArgs Additional arguments.
     */
    public abstract void delete(
            @Nullable List<String> ids,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> extraArgs)
            throws IOException;

    /**
     * Convenience overload: delete by ids from the default collection.
     *
     * <p>Named {@code deleteByIds} rather than overloading {@code delete} so that the
     * cross-language Python bridge sees a single {@code delete} method on the Java side: Pemja's
     * multi-overload matcher cannot dispatch to a method when any argument is Python {@code None}.
     */
    public final void deleteByIds(List<String> ids) throws IOException {
        delete(ids, null, null, Map.of());
    }

    /** Convenience overload: delete by ids from a specific collection. */
    public final void deleteByIds(List<String> ids, String collection) throws IOException {
        delete(ids, collection, null, Map.of());
    }

    /** Convenience overload: delete by filters from the default collection. */
    public final void deleteByFilters(Map<String, Object> filters) throws IOException {
        delete(null, null, filters, Map.of());
    }

    /**
     * Performs vector search using a pre-computed embedding.
     *
     * @param embedding The embedding vector to search with
     * @param limit Maximum number of results to return
     * @param collection The collection to query to. If is null, query the default collection.
     * @param filters Metadata filter in the unified DSL (see class Javadoc); {@code null} = no
     *     filter.
     * @param args Additional arguments for the vector search
     * @return List of documents matching the query embedding
     */
    public abstract List<Document> queryEmbedding(
            float[] embedding,
            int limit,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> args);

    /**
     * Add documents with pre-computed embedding to vector store.
     *
     * @param documents The documents to be added.
     * @param collection The name of the collection to add to. If is null, add to the default
     *     collection.
     * @param extraArgs Additional arguments.
     * @return IDs of the added documents.
     */
    public abstract List<String> addEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException;

    /**
     * Update documents with pre-computed embeddings. Identity is read from {@link
     * Document#getId()}.
     *
     * @param documents Documents carrying id + new content/metadata/embedding.
     * @param collection Target collection. If null, use the default collection.
     * @param extraArgs Additional arguments.
     */
    public abstract void updateEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException;

    /** Generates missing embeddings in document order, preserving precomputed vectors. */
    private void ensureEmbeddings(List<Document> documents) {
        List<Document> pending = new ArrayList<>();
        List<TextBlock> texts = new ArrayList<>();
        for (Document doc : documents) {
            if (doc.getEmbedding() == null) {
                pending.add(doc);
                texts.add(new TextBlock(doc.getContent()));
            }
        }
        if (pending.isEmpty()) {
            return;
        }

        List<float[]> embeddings = requireEmbeddingModel().embed(texts).getEmbeddings();
        if (embeddings.size() != pending.size()) {
            throw new IllegalStateException(
                    "Expected "
                            + pending.size()
                            + " embedding vectors, got "
                            + embeddings.size()
                            + ".");
        }
        if (embeddings.stream().anyMatch(Objects::isNull)) {
            throw new IllegalStateException("Embedding model returned a null vector.");
        }
        for (int i = 0; i < pending.size(); i++) {
            pending.get(i).setEmbedding(embeddings.get(i));
        }
    }

    private BaseEmbeddingModelSetup requireEmbeddingModel() {
        if (embeddingModel == null) {
            throw new IllegalStateException(
                    "No embedding model configured. Set `embedding_model` for text queries and "
                            + "documents without embeddings. For precomputed query vectors, "
                            + "use queryEmbedding().");
        }
        return embeddingModel;
    }
}
