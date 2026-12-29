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

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ErrorCause;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.mapping.DynamicMapping;
import co.elastic.clients.elasticsearch._types.mapping.Property;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteByQueryRequest;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import co.elastic.clients.elasticsearch.core.MgetRequest;
import co.elastic.clients.elasticsearch.core.MgetResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.get.GetResult;
import co.elastic.clients.elasticsearch.core.mget.MultiGetError;
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import co.elastic.clients.elasticsearch.indices.DeleteIndexRequest;
import co.elastic.clients.elasticsearch.indices.ExistsRequest;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.CollectionManageableVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.http.Header;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.message.BasicHeader;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;

import javax.annotation.Nullable;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.apache.flink.agenticstreams.integrations.vectorstores.elasticsearch.ElasticsearchVectorStoreConfiguration.*;

/**
 * Elasticsearch-backed implementation of a vector store.
 *
 * <p>This implementation executes approximate nearest neighbor (ANN) KNN queries against an
 * Elasticsearch index that contains a dense vector field. It integrates with an embedding model
 * (configured via the {@code embedding_model} resource argument inherited from {@link
 * BaseVectorStore}) to convert query text into embeddings and then performs vector search using
 * Elasticsearch's KNN capabilities.
 *
 * <p>See {@link ElasticsearchVectorStoreConfiguration} for initialization options. Supply an index
 * at initialization or a collection for each operation.
 *
 * <pre>{@code
 * ResourceDescriptor desc = ResourceDescriptor.Builder
 *     .newBuilder(ElasticsearchVectorStore.class.getName())
 *     .addInitialArgument("embedding_model", "textEmbedder") // name of embedding resource
 *     .addInitialArgument("index", "my_documents")
 *     .addInitialArgument("vector_field", "content_vector")
 *     .addInitialArgument("dims", 768)
 *     .addInitialArgument("host", "http://localhost:9200")
 *     // Optional auth (API key or basic):
 *     // .addInitialArgument("api_key_base64", "<BASE64_ID_COLON_SECRET>")
 *     // .addInitialArgument("username", "elastic")
 *     // .addInitialArgument("password", "secret")
 *     .build();
 * }</pre>
 */
public class ElasticsearchVectorStore extends BaseVectorStore
        implements CollectionManageableVectorStore {

    /** Default vector dimensionality used when {@code dims} is not provided. */
    public static final int DEFAULT_DIMENSION = 768;
    /** Default request size used by {@code get} when no limit is provided. */
    public static final int MAX_RESULT_WINDOW = 10000;

    public static final String DEFAULT_METADATA_FIELD = "_metadata";
    public static final String DEFAULT_CONTENT_FIELD = "_content";
    public static final String DEFAULT_VECTOR_FIELD = "_vector";

    /** Low-level Elasticsearch client used to execute search requests. */
    private final ElasticsearchClient client;

    /** Default index name. */
    @Nullable private final String index;
    /** Name of the content field to store the document content. */
    private final String contentField;
    /** Name of the metadata field to store additional metadatas. */
    private final String metadataField;
    /** Name of the dense vector field on which KNN queries are executed. */
    private final String vectorField;
    /** Vector dimensionality of the {@link #vectorField}. */
    private final int dims;
    /** Default value for KNN result size (can be overridden per query). */
    private final Integer k;
    /** Default number of ANN candidates for KNN (can be overridden per query). */
    private final Integer numCandidates;
    /** Optional default filter query in Elasticsearch JSON DSL (can be overridden per query). */
    private final String filterQuery;

    private final ObjectMapper mapper = new ObjectMapper();

    /** Whether the content of document is stored in content field. */
    private final boolean storeInContentField;

    /**
     * Creates a new {@code ElasticsearchVectorStore} from the provided descriptor and resource
     * resolver.
     *
     * <p>The constructor reads connection, authentication, and query defaults from the descriptor
     * and prepares an {@link ElasticsearchClient} instance. It also validates required arguments.
     *
     * @param descriptor Resource descriptor containing configuration arguments
     * @param resourceContext Resolves other resources by name and type
     * @throws IllegalArgumentException if required arguments are missing or invalid
     */
    public ElasticsearchVectorStore(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                new ElasticsearchVectorStoreConfiguration(descriptor.getInitialArguments()),
                resourceContext);
    }

    private ElasticsearchVectorStore(
            ElasticsearchVectorStoreConfiguration config, ResourceContext resourceContext) {
        super(config, resourceContext);
        this.storeInContentField = config.get(STORE_IN_CONTENT_FIELD);
        this.index = config.get(INDEX);
        this.vectorField = config.get(VECTOR_FIELD);
        this.contentField = config.get(CONTENT_FIELD);
        this.metadataField = config.get(METADATA_FIELD);
        this.dims = config.get(DIMS);
        this.filterQuery = config.get(FILTER_QUERY);
        this.k = config.get(K);
        this.numCandidates = config.get(NUM_CANDIDATES);

        RestClientBuilder builder = RestClient.builder(config.httpHosts());
        String username = config.get(USERNAME);
        String password = config.get(PASSWORD);
        String apiKeyBase64 = config.get(API_KEY_BASE64);
        String apiKeyId = config.get(API_KEY_ID);
        String apiKeySecret = config.get(API_KEY_SECRET);

        if (apiKeyBase64 != null || (apiKeyId != null && apiKeySecret != null)) {
            // Construct base64 token if only id/secret is provided
            String token = apiKeyBase64;
            if (token == null) {
                String idColonSecret = apiKeyId + ":" + apiKeySecret;
                token =
                        Base64.getEncoder()
                                .encodeToString(idColonSecret.getBytes(StandardCharsets.UTF_8));
            }
            final Header[] defaultHeaders =
                    new Header[] {new BasicHeader("Authorization", "ApiKey " + token)};
            builder.setDefaultHeaders(defaultHeaders);
        } else if (username != null && password != null) {
            final BasicCredentialsProvider creds = new BasicCredentialsProvider();
            creds.setCredentials(
                    AuthScope.ANY, new UsernamePasswordCredentials(username, password));
            builder.setHttpClientConfigCallback(hcb -> hcb.setDefaultCredentialsProvider(creds));
        }

        // Build the REST client and the transport layer used by the high-level client
        final RestClient restClient = builder.build();
        final ElasticsearchTransport transport =
                new RestClientTransport(restClient, new JacksonJsonpMapper());
        this.client = new ElasticsearchClient(transport);
    }

    private String resolveIndex(@Nullable String collection) {
        String target = collection == null ? index : collection;
        validateIndex(target);
        return target;
    }

    @Override
    public void close() throws Exception {
        this.client.close();
    }

    /**
     * Creates the Elasticsearch index for the given collection if it does not already exist.
     *
     * <p>Elasticsearch does not natively support attaching arbitrary metadata to an index, so any
     * {@code metadata} key in {@code kwargs} is ignored. Callers needing to associate metadata with
     * content should store it on the documents themselves.
     */
    @Override
    public void createCollectionIfNotExists(String name, Map<String, Object> kwargs)
            throws Exception {
        validateIndex(name);
        ExistsRequest existsRequest = ExistsRequest.of(e -> e.index(name));
        boolean exists = this.client.indices().exists(existsRequest).value();
        if (!exists) {
            createIndex(name);
        }
    }

    /**
     * Creates an Elasticsearch index with vector field mapping.
     *
     * @param indexName The name of the index to create
     * @throws IOException if the index creation fails
     */
    private void createIndex(String indexName) throws IOException {

        // Build mappings with vector field
        Map<String, Property> properties = new HashMap<>();

        // Add vector field mapping
        Property vectorProperty =
                Property.of(p -> p.denseVector(dv -> dv.dims(this.dims).index(true)));
        properties.put(this.vectorField, vectorProperty);

        // Add text field for content
        Property textProperty = Property.of(p -> p.text(t -> t));
        properties.put(this.contentField, textProperty);

        // Add metadata field mapping
        Property metadataProperty = Property.of(p -> p.object(o -> o));
        properties.put(this.metadataField, metadataProperty);

        CreateIndexRequest createRequest =
                CreateIndexRequest.of(
                        c ->
                                c.index(indexName)
                                        .mappings(
                                                m ->
                                                        m.properties(properties)
                                                                .dynamic(DynamicMapping.True)));

        this.client.indices().create(createRequest);
    }

    @Override
    public void deleteCollection(String name) throws Exception {
        validateIndex(name);
        DeleteIndexRequest deleteIndexRequest = DeleteIndexRequest.of(d -> d.index(name));
        this.client.indices().delete(deleteIndexRequest);
    }

    @Override
    public @Nullable String getDefaultCollection() {
        return index;
    }

    /**
     * Returns configured search defaults that callers can override per query through {@code
     * extraArgs}: {@code k}, {@code num_candidates} and {@code filter_query}. Use the collection
     * argument to select a different index.
     */
    @Override
    public Map<String, Object> getStoreKwargs() {
        final Map<String, Object> m = new HashMap<>();
        if (this.k != null) {
            m.put(K.getKey(), this.k);
        }
        if (this.numCandidates != null) {
            m.put(NUM_CANDIDATES.getKey(), this.numCandidates);
        }
        if (this.filterQuery != null) {
            m.put(FILTER_QUERY.getKey(), this.filterQuery);
        }
        return m;
    }

    /**
     * Retrieve documents from the vector store.
     *
     * <p>When {@code ids} is non-null, documents are retrieved directly by ID and the filter,
     * limit, offset, and {@code filter_query} arguments are not applied. An empty ID list returns
     * no documents, and IDs that do not exist in the index are omitted.
     *
     * <p>Otherwise, {@code filters} provides equality-only matching against document metadata. Each
     * entry is translated to an Elasticsearch {@code term} query on {@code
     * <metadataField>.<key>.keyword}, and multiple entries are combined with AND semantics. Because
     * Elasticsearch dynamic mapping creates {@code .keyword} sub-fields only for strings, filters
     * on non-string metadata values do not match; use a raw {@code filter_query} for those values.
     * A raw Elasticsearch JSON query may also be supplied as {@code filter_query} in {@code
     * extraArgs}; when both forms are present, they are combined with AND semantics.
     *
     * <p>The {@code limit} parameter takes precedence over a {@code limit} value in {@code
     * extraArgs}. If neither limit is provided, the request size defaults to {@link
     * ElasticsearchVectorStore#MAX_RESULT_WINDOW} (10,000). The effective Elasticsearch
     * result-window limit is controlled by the target index's {@code index.max_result_window}
     * setting, which defaults to 10,000 but is configurable. Elasticsearch rejects requests when
     * the combined {@code offset} and request size exceed that setting rather than truncating them.
     * {@code extraArgs} may also contain an {@code offset}.
     *
     * @param ids The IDs of documents to retrieve directly.
     * @param collection The collection name, or null to use the default collection.
     * @param filters Equality-only metadata filters combined with AND semantics.
     * @param limit Maximum number of documents to return for filtered or unfiltered searches.
     * @param extraArgs Additional arguments, including {@code offset} and raw JSON {@code
     *     filter_query}.
     * @return List of documents retrieved.
     */
    @Override
    public List<Document> get(
            @Nullable List<String> ids,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            @Nullable Integer limit,
            Map<String, Object> extraArgs)
            throws IOException {
        if (ids != null && ids.isEmpty()) {
            return List.of();
        }
        String index = resolveIndex(collection);

        if (ids != null) {
            // Get specific documents by IDs
            return getDocumentsByIds(index, ids);
        } else {
            // Get all documents with optional filters, limit or offset.
            Map<String, Object> mergedArgs = new HashMap<>(extraArgs);
            if (limit != null) {
                mergedArgs.put("limit", limit);
            }
            return getDocuments(index, filters, mergedArgs);
        }
    }

    /**
     * Delete documents from the vector store.
     *
     * <p>When {@code ids} is non-null, documents are deleted directly by ID and {@code filters} and
     * {@code filter_query} are not applied. An empty ID list deletes nothing.
     *
     * <p>Otherwise, {@code filters} provides equality-only matching against document metadata. Each
     * entry is translated to an Elasticsearch {@code term} query on {@code
     * <metadataField>.<key>.keyword}, and multiple entries are combined with AND semantics. Because
     * Elasticsearch dynamic mapping creates {@code .keyword} sub-fields only for strings, filters
     * on non-string metadata values do not match; use a raw {@code filter_query} for those values.
     * A raw Elasticsearch JSON query may also be supplied as {@code filter_query} in {@code
     * extraArgs}; when both forms are present, they are combined with AND semantics. If neither
     * form is supplied, all documents in the collection are deleted.
     *
     * @param ids The IDs of documents to delete directly.
     * @param collection The collection name, or null to use the default collection.
     * @param filters Equality-only metadata filters combined with AND semantics.
     * @param extraArgs Additional arguments, including raw JSON {@code filter_query}.
     */
    @Override
    public void delete(
            @Nullable List<String> ids,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> extraArgs)
            throws IOException {
        if (ids != null && ids.isEmpty()) {
            return;
        }
        String index = resolveIndex(collection);

        if (ids != null) {
            // Delete specific documents by IDs
            deleteDocumentsByIds(index, ids);
        } else {
            // Delete all documents with optional filters
            deleteDocuments(index, filters, extraArgs);
        }
    }

    /**
     * Retrieves documents by their IDs using Elasticsearch multi-get API.
     *
     * @param index The index to query
     * @param ids List of document IDs to retrieve
     * @return List of Documents
     * @throws IOException if the request fails
     * @throws JsonProcessingException if JSON processing fails
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private List<Document> getDocumentsByIds(String index, List<String> ids)
            throws IOException, JsonProcessingException {
        MgetRequest mgetRequest = MgetRequest.of(m -> m.index(index).ids(ids));

        MgetResponse<Map<String, Object>> mgetResponse =
                (MgetResponse) this.client.mget(mgetRequest, Map.class);

        List<Document> documents = new ArrayList<>();
        StringBuilder errorMsg = null;
        for (MultiGetResponseItem<Map<String, Object>> item : mgetResponse.docs()) {
            if (item.isResult()) {
                GetResult<Map<String, Object>> getResult = item.result();
                if (!getResult.found()) {
                    continue;
                }
                Map<String, Object> source = getResult.source();
                String id = getResult.id();
                // mget has no relevance score; leave Document.score null.
                Document document = getDocument(id, source, null);
                documents.add(document);
            } else if (item.isFailure()) {
                if (errorMsg == null) {
                    errorMsg = new StringBuilder("Some documents failed to get: ");
                }
                MultiGetError failure = item.failure();
                errorMsg.append(
                        String.format(
                                "id=%s, error=%s; ",
                                failure.id(), formatErrorCause(failure.error())));
            }
        }
        if (errorMsg != null) {
            throw new RuntimeException(errorMsg.toString());
        }
        return documents;
    }

    private static String formatErrorCause(@Nullable ErrorCause error) {
        if (error == null) {
            return "unknown";
        }
        if (error.reason() != null) {
            return error.reason();
        }
        if (error.type() != null) {
            return error.type();
        }
        return error.toString();
    }

    /**
     * Retrieves documents using Elasticsearch search API with optional filters.
     *
     * @param index The index to query
     * @param extraArgs Additional arguments (limit, offset, filter_query, etc.)
     * @return List of Documents
     * @throws IOException if the request fails
     * @throws JsonProcessingException if JSON processing fails
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private List<Document> getDocuments(
            String index, @Nullable Map<String, Object> filters, Map<String, Object> extraArgs)
            throws IOException, JsonProcessingException {
        SearchRequest.Builder builder = new SearchRequest.Builder().index(index);

        // Handle limit (size)
        Integer limit = (Integer) extraArgs.get("limit");
        builder.size(Objects.requireNonNullElse(limit, MAX_RESULT_WINDOW));

        // Handle offset (from)
        Integer offset = (Integer) extraArgs.get("offset");
        if (offset != null) {
            builder.from(offset);
        }

        // Combine the unified filters DSL and the raw filter_query into a single ES query.
        String combined =
                combineQueryJson(
                        (String) extraArgs.get("filter_query"), filtersToBoolMustJson(filters));
        if (combined != null) {
            builder.query(q -> q.withJson(new StringReader(combined)));
        }

        // Execute search
        SearchResponse<Map<String, Object>> searchResponse =
                (SearchResponse) this.client.search(builder.build(), Map.class);

        List<Document> documents = new ArrayList<>();
        for (Hit<Map<String, Object>> hit : searchResponse.hits().hits()) {
            documents.add(getDocument(hit.id(), hit.source(), null));
        }
        return documents;
    }

    /**
     * Deletes documents by their IDs using Elasticsearch bulk delete API.
     *
     * @param index The index to delete from
     * @param ids List of document IDs to delete
     * @throws IOException if the request fails
     */
    private void deleteDocumentsByIds(String index, List<String> ids) throws IOException {
        // Prepare bulk delete operations
        List<BulkOperation> bulkOperations = new ArrayList<>();
        for (String id : ids) {
            bulkOperations.add(BulkOperation.of(bo -> bo.delete(d -> d.index(index).id(id))));
        }

        // Execute bulk delete request
        BulkRequest bulkRequest = BulkRequest.of(br -> br.operations(bulkOperations));
        BulkResponse bulkResponse = this.client.bulk(bulkRequest);

        // Check for errors
        if (bulkResponse.errors()) {
            StringBuilder errorMsg = new StringBuilder("Some documents failed to delete: ");
            bulkResponse.items().stream()
                    .filter(item -> item.error() != null)
                    .forEach(
                            item ->
                                    errorMsg.append(
                                            String.format(
                                                    "id=%s, error=%s; ",
                                                    item.id(), item.error().reason())));
            throw new RuntimeException(errorMsg.toString());
        }
    }

    /**
     * Deletes documents using Elasticsearch delete by query API.
     *
     * @param index The index to delete from
     * @param extraArgs Additional arguments (filter_query, etc.)
     * @throws IOException if the request fails
     */
    private void deleteDocuments(
            String index, @Nullable Map<String, Object> filters, Map<String, Object> extraArgs)
            throws IOException {
        DeleteByQueryRequest.Builder builder = new DeleteByQueryRequest.Builder().index(index);

        String combined;
        try {
            combined =
                    combineQueryJson(
                            (String) extraArgs.get("filter_query"), filtersToBoolMustJson(filters));
        } catch (JsonProcessingException e) {
            throw new IOException("Failed to build delete-by-query filter", e);
        }
        if (combined != null) {
            builder.query(q -> q.withJson(new StringReader(combined)));
        } else {
            // No filter at all → delete every document (match_all).
            builder.query(q -> q.matchAll(ma -> ma));
        }

        // Execute delete by query
        DeleteByQueryResponse response = this.client.deleteByQuery(builder.build());

        // Check for failures
        if (response.failures() != null && !response.failures().isEmpty()) {
            StringBuilder errorMsg = new StringBuilder("Some documents failed to delete: ");
            response.failures()
                    .forEach(
                            failure ->
                                    errorMsg.append(
                                            String.format(
                                                    "id=%s, error=%s; ",
                                                    failure.id(), failure.cause().reason())));
            throw new RuntimeException(errorMsg.toString());
        }
    }

    /**
     * Executes a KNN vector search using a pre-computed embedding.
     *
     * <p>The method prepares a KNN search request using the supplied {@code embedding} and merges
     * default arguments from the store with the provided {@code args}. {@code filters} provides
     * equality-only matching against metadata fields. Each entry targets {@code
     * <metadataField>.<key>.keyword}; multiple entries are combined with AND semantics. Because
     * Elasticsearch dynamic mapping creates {@code .keyword} sub-fields only for strings, filters
     * on non-string metadata values do not match; use a raw {@code filter_query} for those values.
     *
     * <p>A raw Elasticsearch JSON query may also be supplied as {@code filter_query} in {@code
     * args}. When both filter forms are present, they are combined with AND semantics. The combined
     * filter restricts the documents the KNN search may match, so the nearest neighbours are
     * selected from among the matching documents rather than filtered out afterwards. Up to {@code
     * min(k, limit)} matching documents are returned even when the closest vectors overall do not
     * match.
     *
     * @param embedding The embedding vector to search with.
     * @param limit Maximum number of items requested; used as a fallback for {@code k}.
     * @param collection The collection name, or null to use the default collection.
     * @param filters Equality-only metadata filters combined with AND semantics.
     * @param args Additional arguments. Supported keys are {@code k}, {@code num_candidates}, and
     *     raw JSON {@code filter_query}.
     * @return A list of matching documents, possibly empty.
     * @throws RuntimeException if the search request fails.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    @Override
    public List<Document> queryEmbedding(
            float[] embedding,
            int limit,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> args) {
        try {
            String index = resolveIndex(collection);
            if (limit <= 0) {
                throw new IllegalArgumentException("limit must be positive");
            }
            // The Python bridge calls queryEmbedding directly, bypassing BaseVectorStore.query.
            Integer requestedK =
                    ResourceConfiguration.parse(K, args.getOrDefault(K.getKey(), this.k));
            int k = requestedK == null ? ResourceConfiguration.parse(K, limit) : requestedK;
            Integer candidates =
                    ResourceConfiguration.parse(
                            NUM_CANDIDATES,
                            args.getOrDefault(NUM_CANDIDATES.getKey(), this.numCandidates));
            validateCandidates(k, candidates);
            int numCandidates =
                    candidates == null
                            ? Math.min(MAX_CANDIDATES, Math.max(100, 2 * k))
                            : candidates;
            String rawFilter =
                    ResourceConfiguration.parse(
                            FILTER_QUERY, args.getOrDefault(FILTER_QUERY.getKey(), filterQuery));
            String combined = combineQueryJson(rawFilter, filtersToBoolMustJson(filters));

            List<Float> queryVector = new ArrayList<>(embedding.length);
            for (float v : embedding) queryVector.add(v);

            final String finalCombined = combined;
            SearchRequest.Builder builder =
                    new SearchRequest.Builder()
                            .index(index)
                            // k selects neighbours; size bounds hits and defaults to 10.
                            .size(Math.min(limit, k))
                            .knn(
                                    kb -> {
                                        kb.field(this.vectorField)
                                                .queryVector(queryVector)
                                                .k(k)
                                                .numCandidates(numCandidates);
                                        // Filter inside the KNN clause rather than after it, so the
                                        // k nearest neighbours are chosen from the documents that
                                        // match. A post-filter can only discard hits the vector
                                        // search already picked, which yields fewer than k results
                                        // whenever the nearest vectors belong to filtered-out
                                        // documents.
                                        if (finalCombined != null) {
                                            kb.filter(
                                                    f ->
                                                            f.withJson(
                                                                    new StringReader(
                                                                            finalCombined)));
                                        }
                                        return kb;
                                    });

            final SearchResponse<Map<String, Object>> searchResponse =
                    (SearchResponse) this.client.search(builder.build(), Map.class);

            List<Document> documents = new ArrayList<>();
            for (Hit<Map<String, Object>> hit : searchResponse.hits().hits()) {
                documents.add(getDocument(hit.id(), hit.source(), hit.score()));
            }
            return documents;
        } catch (IOException e) {
            throw new RuntimeException("Error performing KNN search", e);
        }
    }

    /**
     * Add documents with pre-computed embedding to vector store.
     *
     * <p>ElasticSearch will set the content of the document to content field.
     */
    @Override
    public List<String> addEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        if (documents == null || documents.isEmpty()) {
            return Collections.emptyList();
        }

        String index = resolveIndex(collection);
        // Prepare bulk operations
        List<BulkOperation> bulkOperations = new ArrayList<>();
        List<String> documentIds = new ArrayList<>();

        for (Document doc : documents) {
            // Generate ID if not provided
            String id = doc.getId();
            if (id == null || id.isEmpty()) {
                id = UUID.randomUUID().toString();
            }
            final String docId = id;
            documentIds.add(docId);

            Map<String, Object> source = new HashMap<>();

            // Add embedding vector if available
            float[] embedding = doc.getEmbedding();
            if (embedding != null && embedding.length > 0) {
                List<Float> embeddingList = new ArrayList<>(embedding.length);
                for (float v : embedding) {
                    embeddingList.add(v);
                }
                source.put(this.vectorField, embeddingList);
            }

            source.put(this.contentField, doc.getContent());

            // Add metadata
            Map<String, Object> metadata = doc.getMetadata();
            if (metadata != null && !metadata.isEmpty()) {
                source.put(this.metadataField, doc.getMetadata());
            }

            // Create index operation for bulk request
            bulkOperations.add(
                    BulkOperation.of(
                            bo -> bo.index(io -> io.index(index).id(docId).document(source))));
        }

        // Execute bulk request
        BulkRequest bulkRequest =
                BulkRequest.of(br -> br.operations(bulkOperations).refresh(Refresh.WaitFor));
        BulkResponse bulkResponse = this.client.bulk(bulkRequest);

        // Check for errors
        if (bulkResponse.errors()) {
            StringBuilder errorMsg = new StringBuilder("Some documents failed to index: ");
            bulkResponse.items().stream()
                    .filter(item -> item.error() != null)
                    .forEach(
                            item ->
                                    errorMsg.append(
                                            String.format(
                                                    "id=%s, error=%s; ",
                                                    item.id(), item.error().reason())));
            throw new RuntimeException(errorMsg.toString());
        }

        return documentIds;
    }

    @SuppressWarnings("unchecked")
    private Document getDocument(String id, Map<String, Object> source, @Nullable Double score)
            throws JsonProcessingException {
        Map<String, Object> metadata = new HashMap<>();
        String content = "";
        if (source != null) {
            Map<String, Object> extra = (Map<String, Object>) source.remove(this.metadataField);
            if (extra != null) {
                metadata.putAll(extra);
            }

            // Elasticsearch supports store document as mappings. If storeInContentField is
            // true,
            // we get the content from the specific field, otherwise, we get the content from
            // all
            // the fields.
            if (this.storeInContentField) {
                content = (String) source.get(this.contentField);
            } else {
                source.remove(this.vectorField);
                content = mapper.writeValueAsString(source);
            }
        }
        return new Document(content, metadata, id, null, score == null ? null : score.floatValue());
    }

    @Override
    public void updateEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        // ES's bulk "index" operation is upsert by id, so the same path that addEmbedding uses
        // works as an update too. The public BaseVectorStore.update() already enforces that every
        // document carries an id, so addEmbedding will not generate new ones here.
        addEmbedding(documents, collection, extraArgs);
    }

    /**
     * Translate the unified equality-only filter DSL into an Elasticsearch {@code bool/must} of
     * {@code term} clauses against {@code <metadataField>.<key>.keyword}, since metadata is stored
     * inside the {@link #metadataField} object and ES dynamic mapping exposes string fields as
     * {@code <field>.keyword} for exact matching. Returns {@code null} when there is nothing to
     * filter on, so callers can fall back to "no query" semantics.
     */
    @Nullable
    private String filtersToBoolMustJson(@Nullable Map<String, Object> filters)
            throws JsonProcessingException {
        if (filters == null || filters.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> must = new ArrayList<>();
        for (Map.Entry<String, Object> entry : filters.entrySet()) {
            String field = this.metadataField + "." + entry.getKey() + ".keyword";
            must.add(Map.of("term", Map.of(field, entry.getValue())));
        }
        return mapper.writeValueAsString(Map.of("bool", Map.of("must", must)));
    }

    /**
     * AND together a raw {@code filter_query} JSON (passed through {@code extraArgs}) and the
     * translated unified-DSL JSON. When only one is present it is returned as-is; when both are
     * present they are wrapped inside an outer {@code bool/must}.
     */
    @Nullable
    @SuppressWarnings({"rawtypes", "unchecked"})
    private String combineQueryJson(@Nullable String raw, @Nullable String dsl)
            throws JsonProcessingException {
        if (raw == null) {
            return dsl;
        }
        if (dsl == null) {
            return raw;
        }
        Map rawObj = mapper.readValue(raw, Map.class);
        Map dslObj = mapper.readValue(dsl, Map.class);
        return mapper.writeValueAsString(Map.of("bool", Map.of("must", List.of(rawObj, dslObj))));
    }
}
