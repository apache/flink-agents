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

package org.apache.flink.agents.integrations.vectorstores.milvus;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.milvus.common.utils.JsonUtils;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.common.IndexParam.MetricType;
import io.milvus.v2.exception.MilvusClientException;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.DropCollectionReq;
import io.milvus.v2.service.collection.request.GetLoadStateReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.index.request.DescribeIndexReq;
import io.milvus.v2.service.index.response.DescribeIndexResp;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.SearchResp;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.utils.StringValidationUtils;
import org.apache.flink.agents.api.vectorstores.BaseVectorStore;
import org.apache.flink.agents.api.vectorstores.CollectionManageableVectorStore;
import org.apache.flink.agents.api.vectorstores.Document;
import org.apache.flink.agents.api.vectorstores.SearchScoreConversions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.UUID;

import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.COLLECTION;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.CONSISTENCY_LEVEL;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.CONTENT_FIELD;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.CONTENT_MAX_LENGTH;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.DB_NAME;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.DIMS;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.ENABLE_PRECHECK;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.ID_FIELD;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.ID_MAX_LENGTH;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.INDEX;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.INDEX_PARAMS;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.INDEX_TYPE;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.LOAD_TIMEOUT_MS;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.MAX_GET_LIMIT;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.METADATA_FIELD;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.METADATA_INDEX_CAST_TYPES;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.METADATA_INDEX_KEYS;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.METRIC_TYPE;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.NUM_SHARDS;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.PASSWORD;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.TOKEN;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.URI;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.USERNAME;
import static org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStoreConfiguration.VECTOR_FIELD;

/**
 * Milvus-backed implementation of a vector store.
 *
 * <p>This implementation executes dense-vector similarity search against a Milvus collection. It
 * integrates with an embedding model (configured via the {@code embedding_model} resource argument
 * inherited from {@link BaseVectorStore}) to convert query text into embeddings and then performs
 * vector search using Milvus' search API.
 *
 * <p>The store creates collections with a simple dense-vector schema:
 *
 * <ul>
 *   <li>{@code id}: VarChar primary key
 *   <li>{@code content}: VarChar document content
 *   <li>{@code metadata}: JSON metadata map
 *   <li>{@code embedding}: FloatVector
 * </ul>
 *
 * <p>Configuration is provided through {@link ResourceDescriptor} arguments. The most relevant ones
 * are:
 *
 * <ul>
 *   <li>{@code collection}, {@code collection_name}, or {@code index} (optional): Target collection
 *       name, in order of precedence. Defaults to {@link #DEFAULT_COLLECTION}.
 *   <li>{@code dims} (optional): Vector dimensionality; defaults to {@link #DEFAULT_DIMENSION}.
 *   <li>{@code vector_field}, {@code content_field}, {@code metadata_field}, {@code id_field}
 *       (optional): Schema field names.
 *   <li>{@code metric_type} (optional): Metric for new indexes. Defaults to {@code COSINE}.
 *       Searches use the target index's metric unless the caller supplies a query metric.
 *   <li>{@code index_type} and {@code index_params} (optional): Milvus vector index settings.
 *   <li>{@code metadata_index_keys} (optional): Additional top-level metadata keys to index as JSON
 *       path indexes. The default keys are {@code user_id}, {@code agent_id}, {@code run_id},
 *       {@code actor_id}, and {@code category}.
 *   <li>{@code metadata_index_cast_types} (optional): Map from metadata key to Milvus JSON index
 *       cast type. Defaults to {@code VARCHAR}; use values such as {@code DOUBLE} for numeric
 *       metadata keys.
 *   <li>{@code num_shards} (optional): Number of Milvus shards to create with the collection;
 *       defaults to {@link #DEFAULT_NUM_SHARDS}. As a rough capacity-planning rule, use about one
 *       shard per 100 million vectors, and increase it for heavier write throughput.
 *   <li>{@code consistency_level} (optional): Milvus consistency level for collection creation,
 *       query and search. Defaults to {@code BOUNDED}. Use {@code STRONG} when immediate
 *       read-after-write visibility is required.
 *   <li>{@code load_timeout_ms} (optional): Timeout used when loading a collection from {@link
 *       #createCollectionIfNotExists(String, Map)}; defaults to {@link #DEFAULT_LOAD_TIMEOUT_MS}.
 *   <li>{@code uri}, or {@code host}/{@code port} (optional): Milvus endpoint. If omitted, defaults
 *       to {@code http://localhost:19530}.
 *   <li>Authentication (optional): Either token auth via {@code token}, or basic auth via {@code
 *       username}/{@code password}.
 * </ul>
 *
 * <p>See {@link MilvusVectorStoreConfiguration} for all initialization parameters. An embedding
 * model is optional when callers supply vectors.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * ResourceDescriptor desc = ResourceDescriptor.Builder
 *     .newBuilder(MilvusVectorStore.class.getName())
 *     .addInitialArgument("embedding_model", "textEmbedder")
 *     .addInitialArgument("uri", "http://localhost:19530")
 *     .addInitialArgument("collection", "my_documents")
 *     .addInitialArgument("dims", 768)
 *     .addInitialArgument("metric_type", "COSINE")
 *     .addInitialArgument("index_type", "AUTOINDEX")
 *     .build();
 * }</pre>
 */
public class MilvusVectorStore extends BaseVectorStore implements CollectionManageableVectorStore {

    private static final Logger LOG = LoggerFactory.getLogger(MilvusVectorStore.class);

    /**
     * Default collection name used when {@code collection}, {@code collection_name}, and {@code
     * index} are omitted.
     */
    public static final String DEFAULT_COLLECTION = "flink_agents_milvus_collection";
    /** Default primary key field name. */
    public static final String DEFAULT_ID_FIELD = "id";
    /** Default field name used to store document content. */
    public static final String DEFAULT_CONTENT_FIELD = "content";
    /** Default JSON field name used to store document metadata. */
    public static final String DEFAULT_METADATA_FIELD = "metadata";
    /** Default FloatVector field name on which Milvus search is executed. */
    public static final String DEFAULT_VECTOR_FIELD = "embedding";
    /** Default index name for the full metadata JSON index. */
    public static final String DEFAULT_METADATA_INDEX_NAME = "metadata_json_index";
    /** Metadata keys that are commonly used by Mem0 and vector-store filter callers. */
    public static final List<String> DEFAULT_METADATA_INDEX_KEYS =
            List.of("user_id", "agent_id", "run_id", "actor_id", "category");
    /** Default Milvus JSON cast type used for metadata path indexes. */
    public static final String DEFAULT_METADATA_INDEX_CAST_TYPE = "VARCHAR";
    /** Default vector dimensionality used when {@code dims} is not provided. */
    public static final int DEFAULT_DIMENSION = 768;
    /** The maximum number of documents that can be retrieved by get when limit is omitted. */
    public static final int DEFAULT_MAX_GET_LIMIT = 10000;
    /** Default maximum length for the VarChar primary key field. */
    public static final int DEFAULT_ID_MAX_LENGTH = 65535;
    /** Default maximum length for the VarChar content field. */
    public static final int DEFAULT_CONTENT_MAX_LENGTH = 65535;
    /** Default number of Milvus shards used when creating a collection. */
    public static final int DEFAULT_NUM_SHARDS = 1;
    /** Default timeout for synchronous collection load operations. */
    public static final long DEFAULT_LOAD_TIMEOUT_MS = 120000L;

    private final MilvusVectorStoreConfiguration config;
    /** Milvus connection configuration built from the resource descriptor. */
    private final ConnectConfig connectConfig;
    /** Optional Milvus database name. */
    private final @Nullable String databaseName;

    private final Map<String, Object> storeKwargs;
    /** Lazily-created Milvus client used to execute collection and vector requests. */
    private transient volatile @Nullable MilvusClientV2 client;

    /**
     * Creates a new {@code MilvusVectorStore} from the provided descriptor and resource resolver.
     *
     * <p>The constructor reads connection, authentication, schema, index, and query defaults from
     * the descriptor and prepares a {@link ConnectConfig}. The Milvus client itself is created
     * lazily on first use. Validation runs before {@link BaseVectorStore} reads the embedding model
     * reference.
     *
     * @param descriptor Resource descriptor containing configuration arguments
     * @param resourceContext Context used to resolve other resources by name and type
     */
    public MilvusVectorStore(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                MilvusVectorStoreConfiguration.fromArguments(descriptor.getInitialArguments()));
    }

    private MilvusVectorStore(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            MilvusVectorStoreConfiguration config) {
        super(
                descriptor.getInitialArguments() == null
                        ? new ResourceDescriptor(
                                descriptor.getModule(), descriptor.getClazz(), Map.of())
                        : descriptor,
                resourceContext);
        this.config = config;
        this.connectConfig = buildConnectionConfig(config);
        this.databaseName = connectConfig.getDbName();
        this.storeKwargs = buildStoreKwargs();
    }

    private static ConnectConfig buildConnectionConfig(MilvusVectorStoreConfiguration config) {
        var builder =
                ConnectConfig.builder()
                        .uri(config.endpoint)
                        .dbName(config.get(DB_NAME))
                        .enablePrecheck(config.get(ENABLE_PRECHECK))
                        .token(config.get(TOKEN));
        if (config.get(USERNAME) != null) {
            builder.username(config.get(USERNAME)).password(config.get(PASSWORD));
        }
        return builder.build();
    }

    /**
     * BaseVectorStore merges these defaults into queries. A creation metric would mask an omitted
     * query metric.
     */
    private Map<String, Object> buildStoreKwargs() {
        Map<String, Object> defaults = new HashMap<>();
        for (var field : MilvusVectorStoreConfiguration.FIELDS) {
            defaults.put(field.getKey(), config.get(field));
        }
        defaults.put(DIMS.getKey(), config.get(DIMS));
        defaults.put(NUM_SHARDS.getKey(), config.get(NUM_SHARDS));
        defaults.put(LOAD_TIMEOUT_MS.getKey(), config.get(LOAD_TIMEOUT_MS));
        defaults.put(URI.getKey(), connectConfig.getUri());
        if (databaseName != null) {
            defaults.put(DB_NAME.getKey(), databaseName);
        }
        defaults.put(COLLECTION.getKey(), config.get(COLLECTION));
        defaults.put(INDEX.getKey(), config.get(COLLECTION));
        defaults.put(INDEX_TYPE.getKey(), config.get(INDEX_TYPE).name());
        defaults.put(CONSISTENCY_LEVEL.getKey(), config.get(CONSISTENCY_LEVEL).name());
        defaults.put(INDEX_PARAMS.getKey(), config.indexParams);
        defaults.put(METADATA_INDEX_KEYS.getKey(), List.copyOf(config.metadataIndexes.keySet()));
        defaults.put(METADATA_INDEX_CAST_TYPES.getKey(), config.metadataIndexes);
        return Map.copyOf(defaults);
    }

    @Override
    public synchronized void close() {
        if (client != null) {
            client.close();
            client = null;
        }
    }

    @Override
    public String getDefaultCollection() {
        return config.get(COLLECTION);
    }

    /**
     * Returns default store-level arguments collected from the descriptor.
     *
     * <p>The returned map excludes credentials and the index creation metric. Queries without an
     * explicit metric use the target index's metric.
     *
     * @return read-only map of default store arguments such as {@code uri}, {@code collection},
     *     {@code vector_field}, {@code dims}, {@code index_type}, and {@code num_shards}.
     */
    @Override
    public Map<String, Object> getStoreKwargs() {
        return storeKwargs;
    }

    /** Returns the lazily-created Milvus client. */
    private MilvusClientV2 client() {
        MilvusClientV2 current = this.client;
        if (current == null) {
            synchronized (this) {
                current = this.client;
                if (current == null) {
                    current = new MilvusClientV2(connectConfig);
                    this.client = current;
                }
            }
        }
        return current;
    }

    /**
     * Creates the Milvus collection for the given name if it does not already exist.
     *
     * <p>The created schema contains a VarChar primary key, a VarChar content field, a nullable
     * JSON metadata field, and one FloatVector field. Vector index settings can be supplied through
     * {@code kwargs}; otherwise descriptor defaults are used. The collection is loaded before this
     * method returns, including the case where it already existed.
     *
     * <p>Overrides apply only to this call. For an existing collection, only {@code
     * load_timeout_ms} applies.
     */
    @Override
    public void createCollectionIfNotExists(String name, Map<String, Object> kwargs) {
        long timeout = config.get(LOAD_TIMEOUT_MS, kwargs);
        if (hasCollection(name)) {
            ensureCollectionLoaded(name, timeout);
            return;
        }

        CreateCollectionReq.CollectionSchema schema = client().createSchema();
        schema.setEnableDynamicField(false);
        schema.addField(
                AddFieldReq.builder()
                        .fieldName(config.get(ID_FIELD))
                        .dataType(DataType.VarChar)
                        .isPrimaryKey(Boolean.TRUE)
                        .autoID(Boolean.FALSE)
                        .maxLength(config.get(ID_MAX_LENGTH, kwargs))
                        .build());
        schema.addField(
                AddFieldReq.builder()
                        .fieldName(config.get(CONTENT_FIELD))
                        .dataType(DataType.VarChar)
                        .maxLength(config.get(CONTENT_MAX_LENGTH, kwargs))
                        .build());
        schema.addField(
                AddFieldReq.builder()
                        .fieldName(config.get(METADATA_FIELD))
                        .dataType(DataType.JSON)
                        .isNullable(Boolean.TRUE)
                        .build());
        schema.addField(
                AddFieldReq.builder()
                        .fieldName(config.get(VECTOR_FIELD))
                        .dataType(DataType.FloatVector)
                        .dimension(config.get(DIMS, kwargs))
                        .build());

        IndexParam vectorIndex =
                IndexParam.builder()
                        .fieldName(config.get(VECTOR_FIELD))
                        .indexType(config.get(INDEX_TYPE, kwargs))
                        .metricType(config.get(METRIC_TYPE, kwargs))
                        .extraParams(config.indexParams(kwargs))
                        .build();
        List<IndexParam> indexParams = new ArrayList<>();
        indexParams.add(vectorIndex);
        indexParams.add(
                metadataIndex(DEFAULT_METADATA_INDEX_NAME, config.get(METADATA_FIELD), "JSON"));
        config.metadataIndexes(kwargs)
                .forEach(
                        (key, type) -> {
                            String indexName =
                                    String.join("_", config.get(METADATA_FIELD), key, "json_index");
                            indexParams.add(metadataIndex(indexName, metadataPath(key), type));
                        });

        var builder =
                CreateCollectionReq.builder()
                        .databaseName(databaseName)
                        .collectionName(name)
                        .collectionSchema(schema)
                        .consistencyLevel(config.get(CONSISTENCY_LEVEL))
                        .numShards(config.get(NUM_SHARDS, kwargs))
                        .indexParams(indexParams);
        client().createCollection(builder.build());
        ensureCollectionLoaded(name, timeout);
    }

    /** Deletes the Milvus collection with the given name. */
    @Override
    public void deleteCollection(String name) {
        var builder =
                DropCollectionReq.builder()
                        .databaseName(databaseName)
                        .collectionName(name)
                        .async(Boolean.FALSE);
        client().dropCollection(builder.build());
    }

    /**
     * Retrieve documents from the vector store.
     *
     * <p>If {@code ids} are provided, this method queries by primary key and ignores {@code
     * filters} and {@code limit} per the {@link BaseVectorStore} contract. Otherwise it queries
     * with either the unified equality-only {@code filters} DSL or an all-rows fallback expression.
     *
     * @param ids The ids of the documents.
     * @param collection The name of the collection to retrieve from. If null, retrieve from the
     *     default collection.
     * @param filters Unified equality-only filter DSL matched against metadata JSON fields.
     * @param limit Maximum number of documents to return. When null, uses the configured {@code
     *     max_get_limit}.
     * @param extraArgs Additional Milvus-specific arguments.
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
        var request =
                QueryReq.builder()
                        .databaseName(databaseName)
                        .collectionName(resolveCollection(collection))
                        .outputFields(outputFields())
                        .consistencyLevel(config.get(CONSISTENCY_LEVEL));
        if (ids != null) {
            request.ids(new ArrayList<>(ids));
        } else {
            var filter = new MetadataFilter(filters);
            request.filter(filter.orAllRows())
                    .filterTemplateValues(filter.values)
                    .limit(limit == null ? config.get(MAX_GET_LIMIT) : limit);
        }
        return queryResultsToDocuments(client().query(request.build()).getQueryResults());
    }

    /**
     * Delete documents in the vector store.
     *
     * <p>If ids are provided, this method deletes the corresponding primary keys. Otherwise it
     * deletes documents matched by the unified equality-only {@code filters} DSL. If no filter is
     * provided, it deletes all documents in the target collection.
     *
     * @param ids The ids of the documents.
     * @param collection The name of the collection the documents belong to. If null, use the
     *     default collection.
     * @param filters Unified equality-only filter DSL matched against metadata JSON fields.
     * @param extraArgs Additional Milvus-specific arguments.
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
        var request =
                DeleteReq.builder()
                        .databaseName(databaseName)
                        .collectionName(resolveCollection(collection));
        if (ids != null) {
            request.ids(new ArrayList<>(ids));
        } else {
            var filter = new MetadataFilter(filters);
            request.filter(filter.orAllRows()).filterTemplateValues(filter.values);
        }
        client().delete(request.build());
    }

    /**
     * Executes a Milvus vector search using a pre-computed embedding.
     *
     * <p>The method searches the configured vector field and returns only document id, content, and
     * metadata as output fields. The score is the cosine similarity, inner product, or {@code 1 /
     * (1 + distance)} for L2, where distance is the squared Euclidean distance.
     *
     * <p>Searches use {@code search_params.metric_type}, then the query's {@code metric_type}, then
     * the current index metric. If lookup fails, Milvus chooses the metric and hits have no score.
     *
     * @param embedding The embedding vector to search with
     * @param limit Maximum number of nearest neighbors to return
     * @param collection The collection to search. If null, search the default collection.
     * @param filters Unified equality-only filter DSL matched against metadata JSON fields.
     * @param args Additional arguments. Supported keys include {@code metric_type} and {@code
     *     search_params}.
     * @return A list of matching documents, possibly empty
     */
    @Override
    public List<Document> queryEmbedding(
            float[] embedding,
            int limit,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> args) {
        String targetCollection = resolveCollection(collection);
        var filter = new MetadataFilter(filters);
        Map<String, Object> searchParams = searchParams(args.get("search_params"));
        // Only a metric sent to Milvus can be used to interpret the returned scores.
        Object override = searchParams.remove(METRIC_TYPE.getKey());
        if (override == null) {
            override = args.get(METRIC_TYPE.getKey());
        }
        MetricType metric =
                override == null
                        ? indexMetric(targetCollection)
                        : ResourceConfiguration.parse(METRIC_TYPE, override);
        var builder =
                SearchReq.builder()
                        .databaseName(databaseName)
                        .collectionName(targetCollection)
                        .annsField(config.get(VECTOR_FIELD))
                        .metricType(metric)
                        .data(List.of(new FloatVec(embedding)))
                        .limit(limit)
                        .outputFields(outputFields())
                        .consistencyLevel(config.get(CONSISTENCY_LEVEL));
        if (!filter.expression.isEmpty()) {
            builder.filter(filter.expression).filterTemplateValues(filter.values);
        }
        if (!searchParams.isEmpty()) {
            builder.searchParams(searchParams);
        }

        SearchResp resp = client().search(builder.build());
        List<List<SearchResp.SearchResult>> groups = resp.getSearchResults();
        if (groups == null || groups.isEmpty()) {
            return Collections.emptyList();
        }
        List<Document> docs = new ArrayList<>(groups.get(0).size());
        for (SearchResp.SearchResult result : groups.get(0)) {
            docs.add(
                    entityToDocument(
                            result.getEntity(),
                            result.getId(),
                            toScore(metric, result.getScore())));
        }
        return docs;
    }

    /** A collection may have been created by a different store or with a one-off override. */
    @Nullable
    private MetricType indexMetric(String collection) {
        DescribeIndexReq request =
                DescribeIndexReq.builder()
                        .databaseName(databaseName)
                        .collectionName(collection)
                        .fieldName(config.get(VECTOR_FIELD))
                        .build();
        MilvusClientV2 milvus = client();
        DescribeIndexResp response;
        try {
            response = milvus.describeIndex(request);
        } catch (MilvusClientException e) {
            // Search can succeed without permission to read index metadata.
            LOG.debug(
                    "Cannot read the metric for {}.{}. Returning hits without scores.",
                    collection,
                    request.getFieldName(),
                    e);
            return null;
        }
        DescribeIndexResp.IndexDesc index =
                response.getIndexDescByFieldName(request.getFieldName());
        MetricType metric = index == null ? null : index.getMetricType();
        return MilvusVectorStoreConfiguration.FLOAT_METRICS.getValues().contains(metric)
                ? metric
                : null;
    }

    /**
     * Add documents with pre-computed embeddings to the vector store.
     *
     * <p>Documents without ids get generated UUIDs. Add always uses Milvus insert; callers should
     * use {@link #updateEmbedding(List, String, Map)} when they need to replace existing documents.
     * Each document must already contain an embedding; the public {@link BaseVectorStore#add(List,
     * String, Map)} path handles auto-embedding before it reaches this method.
     *
     * @return List of document ids written to Milvus
     */
    @Override
    public List<String> addEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        if (documents == null || documents.isEmpty()) {
            return Collections.emptyList();
        }
        String targetCollection = resolveCollection(collection);

        List<JsonObject> rows = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (Document doc : documents) {
            String id = doc.getId();
            if (id == null || id.isEmpty()) {
                id = UUID.randomUUID().toString();
            }
            ids.add(id);
            rows.add(toRow(id, doc));
        }
        insertRows(targetCollection, rows);
        return ids;
    }

    /**
     * Update documents with pre-computed embeddings.
     *
     * <p>Milvus upsert rewrites rows by primary key. The public {@link BaseVectorStore#update(List,
     * String, Map)} path already enforces that every document carries an id.
     */
    @Override
    public void updateEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        String targetCollection = resolveCollection(collection);

        List<JsonObject> rows = new ArrayList<>();
        for (Document doc : documents) {
            rows.add(toRow(Objects.requireNonNull(doc.getId()), doc));
        }
        upsertRows(targetCollection, rows);
    }

    /** Writes rows using Milvus insert. */
    private void insertRows(String targetCollection, List<JsonObject> rows) {
        var builder =
                InsertReq.builder()
                        .databaseName(databaseName)
                        .collectionName(targetCollection)
                        .data(rows);
        client().insert(builder.build());
    }

    /** Writes rows using Milvus upsert, so repeated ids replace the existing entity. */
    private void upsertRows(String targetCollection, List<JsonObject> rows) {
        var builder =
                UpsertReq.builder()
                        .databaseName(databaseName)
                        .collectionName(targetCollection)
                        .data(rows)
                        .partialUpdate(false);
        client().upsert(builder.build());
    }

    /** Converts a {@link Document} into the row object expected by Milvus insert/upsert APIs. */
    private JsonObject toRow(String id, Document doc) {
        if (doc.getEmbedding() == null) {
            throw new IllegalArgumentException("Document embedding must not be null.");
        }
        JsonObject row = new JsonObject();
        row.addProperty(config.get(ID_FIELD), id);
        row.addProperty(config.get(CONTENT_FIELD), doc.getContent());
        row.add(config.get(METADATA_FIELD), JsonUtils.toJsonTree(doc.getMetadata()));
        row.add(config.get(VECTOR_FIELD), JsonUtils.toJsonTree(doc.getEmbedding()));
        return row;
    }

    /** Checks whether a collection exists in the configured Milvus database. */
    private boolean hasCollection(String collectionName) {
        var builder =
                HasCollectionReq.builder()
                        .databaseName(databaseName)
                        .collectionName(collectionName);
        return client().hasCollection(builder.build());
    }

    /** Loads the collection when Milvus reports that it is not loaded yet. */
    private void ensureCollectionLoaded(String collectionName, long timeoutMs) {
        var stateBuilder =
                GetLoadStateReq.builder().databaseName(databaseName).collectionName(collectionName);
        if (Boolean.TRUE.equals(client().getLoadState(stateBuilder.build()))) {
            return;
        }

        var loadBuilder =
                LoadCollectionReq.builder()
                        .databaseName(databaseName)
                        .collectionName(collectionName)
                        .sync(Boolean.TRUE)
                        .timeout(timeoutMs);
        client().loadCollection(loadBuilder.build());
    }

    private IndexParam metadataIndex(String name, String path, String castType) {
        return IndexParam.builder()
                .fieldName(config.get(METADATA_FIELD))
                .indexName(name)
                .indexType(IndexParam.IndexType.AUTOINDEX)
                .extraParams(Map.of("json_path", path, "json_cast_type", castType))
                .build();
    }

    /**
     * Milvus uses the same JSON subscript syntax for path indexes and filters.
     *
     * <p>Upper layers pass filters as logical keys such as {@code user_id}. This method maps each
     * key to the Milvus path expression {@code metadata["user_id"]}.
     */
    private String metadataPath(String key) {
        return String.format("%s[%s]", config.get(METADATA_FIELD), JsonUtils.toJson(key));
    }

    /**
     * Resolves the effective collection name.
     *
     * <p>Precedence is: explicit method argument, then the descriptor default. The descriptor
     * accepts the {@code index} alias to stay compatible with Elasticsearch-style configuration,
     * but per-call target collection selection should use the dedicated method parameter.
     */
    private String resolveCollection(@Nullable String collectionName) {
        return collectionName == null ? getDefaultCollection() : collectionName;
    }

    /**
     * Output fields requested from Milvus for retrieval/search results.
     *
     * <p>The vector field is intentionally omitted: upper layers only require id, content,
     * metadata, and the search score supplied separately by Milvus search results.
     */
    private List<String> outputFields() {
        return List.of(config.get(ID_FIELD), config.get(CONTENT_FIELD), config.get(METADATA_FIELD));
    }

    /** Converts Milvus query/get results into Flink Agents documents. */
    private List<Document> queryResultsToDocuments(@Nullable List<QueryResp.QueryResult> results) {
        if (results == null || results.isEmpty()) {
            return Collections.emptyList();
        }
        List<Document> docs = new ArrayList<>();
        for (QueryResp.QueryResult result : results) {
            docs.add(entityToDocument(result.getEntity(), null, null));
        }
        return docs;
    }

    @Nullable
    private static Float toScore(@Nullable MetricType metric, @Nullable Float value) {
        if (metric == MetricType.L2) {
            return SearchScoreConversions.reciprocalOfOnePlus(value);
        }
        return metric == MetricType.COSINE || metric == MetricType.IP ? value : null;
    }

    /**
     * Converts a Milvus entity map into a {@link Document}.
     *
     * <p>Embeddings are not reconstructed from result rows because the vector field is not
     * requested in {@link #outputFields()}. Search scores are carried separately from Milvus search
     * results.
     */
    private Document entityToDocument(
            Map<String, Object> entity, @Nullable Object resultId, @Nullable Float score) {
        Object idValue = resultId == null ? entity.get(config.get(ID_FIELD)) : resultId;
        String id = Objects.toString(idValue, null);
        String content = Objects.toString(entity.get(config.get(CONTENT_FIELD)), "");
        Map<String, Object> metadata = objectToMap(entity.get(config.get(METADATA_FIELD)));
        return new Document(content, metadata, id, null, score);
    }

    /** Query arguments must be objects with nonblank string keys. */
    private static Map<String, Object> searchParams(@Nullable Object value) {
        if (value != null && !(value instanceof Map) && !(value instanceof JsonObject)) {
            throw new IllegalArgumentException("search_params: expected a map");
        }
        Map<String, Object> params = objectToMap(value);
        for (Object key : params.keySet()) {
            StringValidationUtils.requireNonBlank(key, "search_params key");
        }
        return params;
    }

    /** Copy map-like values so extracting the metric never changes the caller's parameters. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> objectToMap(@Nullable Object value) {
        if (value instanceof Map) {
            return new LinkedHashMap<>((Map<String, Object>) value);
        }
        if (value instanceof JsonElement) {
            return JsonUtils.fromJson((JsonElement) value, Map.class);
        }
        return Collections.emptyMap();
    }

    /** Bind values through the SDK. Filter keys need not be valid placeholder names. */
    private final class MetadataFilter {
        final String expression;
        final Map<String, Object> values = new LinkedHashMap<>();

        MetadataFilter(@Nullable Map<String, Object> filters) {
            if (filters == null || filters.isEmpty()) {
                expression = "";
                return;
            }
            StringJoiner clauses = new StringJoiner(" and ");
            for (Map.Entry<String, Object> entry : filters.entrySet()) {
                String path = metadataPath(entry.getKey());
                clauses.add(String.format("%s == %s", path, operand(entry.getValue())));
            }
            expression = clauses.toString();
        }

        private String operand(Object value) {
            if (value instanceof String
                    || value instanceof Boolean
                    || value instanceof Integer
                    || value instanceof Long
                    || value instanceof Double) {
                String name = String.format(Locale.ROOT, "v%d", values.size());
                values.put(name, value);
                return String.format("{%s}", name);
            }
            // Preserve other JSON numbers without narrowing them to an SDK template type.
            if (value instanceof Number) {
                return JsonUtils.toJson(value);
            }
            throw new UnsupportedOperationException(
                    "MilvusVectorStore filters support equality shorthand only.");
        }

        String orAllRows() {
            return expression.isEmpty()
                    ? String.format("%s != \"\"", config.get(ID_FIELD))
                    : expression;
        }
    }
}
