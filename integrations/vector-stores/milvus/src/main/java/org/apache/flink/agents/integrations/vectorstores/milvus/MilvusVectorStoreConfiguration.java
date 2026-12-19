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

import io.milvus.v2.common.ConsistencyLevel;
import io.milvus.v2.common.IndexParam.IndexType;
import io.milvus.v2.common.IndexParam.MetricType;
import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.utils.StringValidationUtils;

import javax.annotation.Nullable;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Initialization parameters for {@link MilvusVectorStore}. */
@Experimental(since = ApiVersions.V1_0_0)
public final class MilvusVectorStoreConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.VectorStore.MILVUS_VECTOR_STORE;

    public static final ResourceOption<String> EMBEDDING_MODEL =
            ResourceOption.builder("embedding_model", String.class)
                    .description(
                            "Embedding model resource for text queries and documents without vectors.")
                    .build();
    public static final ResourceOption<String> URI =
            ResourceOption.builder("uri", String.class)
                    .description(
                            "Milvus HTTP or HTTPS endpoint. Takes precedence over host and port.")
                    .build();
    public static final ResourceOption<String> HOST =
            ResourceOption.builder("host", String.class)
                    .defaultValue("localhost")
                    .description("Milvus host when uri is omitted.")
                    .build();
    public static final ResourceOption<Integer> PORT =
            ResourceOption.builder("port", Integer.class)
                    .defaultValue(19530)
                    .constraint(NumericRange.closed(1, 65535))
                    .description("Milvus port for a bare host name.")
                    .build();
    public static final ResourceOption<String> DB_NAME =
            ResourceOption.builder("db_name", String.class)
                    .description("Database to use unless the endpoint includes a database path.")
                    .build();
    public static final ResourceOption<String> TOKEN =
            ResourceOption.builder("token", String.class)
                    .description(
                            "Milvus access token. Mutually exclusive with username and password.")
                    .build();
    public static final ResourceOption<String> USERNAME =
            ResourceOption.builder("username", String.class)
                    .description("Milvus user name for password authentication.")
                    .build();
    public static final ResourceOption<String> PASSWORD =
            ResourceOption.builder("password", String.class)
                    .description("Milvus password. Requires username.")
                    .build();
    public static final ResourceOption<Boolean> ENABLE_PRECHECK =
            ResourceOption.builder("enable_precheck", Boolean.class)
                    .defaultValue(false)
                    .description("Enable Milvus SDK request prechecks.")
                    .build();

    public static final ResourceOption<String> COLLECTION =
            ResourceOption.builder("collection", String.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_COLLECTION)
                    .description(
                            "Default target collection. Takes precedence over collection_name and index.")
                    .build();
    public static final ResourceOption<String> COLLECTION_NAME =
            ResourceOption.builder("collection_name", String.class)
                    .description("Alias for collection. Takes precedence over index.")
                    .build();
    public static final ResourceOption<String> INDEX =
            ResourceOption.builder("index", String.class)
                    .description(
                            "Collection alias when collection and collection_name are omitted.")
                    .build();
    public static final ResourceOption<String> ID_FIELD =
            ResourceOption.builder("id_field", String.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_ID_FIELD)
                    .description("VarChar primary key field.")
                    .build();
    public static final ResourceOption<String> CONTENT_FIELD =
            ResourceOption.builder("content_field", String.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_CONTENT_FIELD)
                    .description("VarChar document content field.")
                    .build();
    public static final ResourceOption<String> METADATA_FIELD =
            ResourceOption.builder("metadata_field", String.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_METADATA_FIELD)
                    .description("JSON document metadata field.")
                    .build();
    public static final ResourceOption<String> VECTOR_FIELD =
            ResourceOption.builder("vector_field", String.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_VECTOR_FIELD)
                    .description("FloatVector field for embeddings.")
                    .build();
    public static final ResourceOption<Integer> DIMS =
            ResourceOption.builder("dims", Integer.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_DIMENSION)
                    .constraint(NumericRange.atLeast(2))
                    .description("Embedding dimension for new collections.")
                    .build();
    public static final ResourceOption<Integer> ID_MAX_LENGTH =
            ResourceOption.builder("id_max_length", Integer.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_ID_MAX_LENGTH)
                    .constraint(NumericRange.closed(1, 65535))
                    .description("Maximum primary key length in bytes for new collections.")
                    .build();
    public static final ResourceOption<Integer> CONTENT_MAX_LENGTH =
            ResourceOption.builder("content_max_length", Integer.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_CONTENT_MAX_LENGTH)
                    .constraint(NumericRange.closed(1, 65535))
                    .description("Maximum content length in bytes for new collections.")
                    .build();

    static final AllowedValues<MetricType> FLOAT_METRICS =
            new AllowedValues<>(EnumSet.of(MetricType.COSINE, MetricType.IP, MetricType.L2));

    public static final ResourceOption<MetricType> METRIC_TYPE =
            ResourceOption.builder("metric_type", MetricType.class)
                    .defaultValue(MetricType.COSINE)
                    .constraint(FLOAT_METRICS)
                    .description(
                            "Metric for new FloatVector indexes. Queries default to the actual index metric.")
                    .build();
    public static final ResourceOption<IndexType> INDEX_TYPE =
            ResourceOption.builder("index_type", IndexType.class)
                    .defaultValue(IndexType.AUTOINDEX)
                    .constraint(
                            new AllowedValues<>(
                                    EnumSet.of(
                                            IndexType.FLAT,
                                            IndexType.IVF_FLAT,
                                            IndexType.IVF_SQ8,
                                            IndexType.IVF_PQ,
                                            IndexType.HNSW,
                                            IndexType.HNSW_SQ,
                                            IndexType.HNSW_PQ,
                                            IndexType.HNSW_PRQ,
                                            IndexType.DISKANN,
                                            IndexType.AUTOINDEX,
                                            IndexType.SCANN,
                                            IndexType.IVF_RABITQ,
                                            IndexType.AISAQ,
                                            IndexType.GPU_IVF_FLAT,
                                            IndexType.GPU_IVF_PQ,
                                            IndexType.GPU_BRUTE_FORCE,
                                            IndexType.GPU_CAGRA)))
                    .description("FloatVector index type for new collections.")
                    .build();
    public static final ResourceOption<Map> INDEX_PARAMS =
            ResourceOption.builder("index_params", Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "Additional Milvus vector index parameters, excluding index_type and metric_type.")
                    .build();
    public static final ResourceOption<List> METADATA_INDEX_KEYS =
            ResourceOption.builder("metadata_index_keys", List.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_METADATA_INDEX_KEYS)
                    .description("Top-level JSON keys to index in addition to the built-in keys.")
                    .build();
    public static final ResourceOption<Map> METADATA_INDEX_CAST_TYPES =
            ResourceOption.builder("metadata_index_cast_types", Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "JSON path index cast types by metadata key. Unspecified keys use VARCHAR.")
                    .build();
    public static final ResourceOption<Integer> NUM_SHARDS =
            ResourceOption.builder("num_shards", Integer.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_NUM_SHARDS)
                    .constraint(NumericRange.atLeast(1))
                    .description("Number of shards for new collections.")
                    .build();
    public static final ResourceOption<ConsistencyLevel> CONSISTENCY_LEVEL =
            ResourceOption.builder("consistency_level", ConsistencyLevel.class)
                    .defaultValue(ConsistencyLevel.BOUNDED)
                    .description(
                            "Milvus consistency level for collection creation, reads and searches.")
                    .build();
    public static final ResourceOption<Integer> MAX_GET_LIMIT =
            ResourceOption.builder("max_get_limit", Integer.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_MAX_GET_LIMIT)
                    .constraint(NumericRange.atLeast(1))
                    .description("Default get limit when neither IDs nor a limit are supplied.")
                    .build();
    public static final ResourceOption<Long> LOAD_TIMEOUT_MS =
            ResourceOption.builder("load_timeout_ms", Long.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_LOAD_TIMEOUT_MS)
                    .constraint(NumericRange.greaterThan(0L))
                    .description(
                            "Timeout in milliseconds for an explicit synchronous collection load.")
                    .build();

    static final List<ResourceOption<String>> FIELDS =
            List.of(ID_FIELD, CONTENT_FIELD, METADATA_FIELD, VECTOR_FIELD);
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z_][a-zA-Z_0-9]*");

    private static final Set<String> JSON_CAST_TYPES =
            Set.of(
                    "BOOL",
                    "DOUBLE",
                    "VARCHAR",
                    "JSON",
                    "ARRAY_BOOL",
                    "ARRAY_DOUBLE",
                    "ARRAY_VARCHAR");

    final String endpoint;
    final Map<String, Object> indexParams;
    final Map<String, String> metadataIndexes;

    static MilvusVectorStoreConfiguration fromArguments(@Nullable Map<String, Object> arguments) {
        if (arguments == null) {
            arguments = Map.of();
        }
        // Check raw values before ResourceConfiguration converts them to strings.
        for (var option : List.of(EMBEDDING_MODEL, URI, HOST, TOKEN, USERNAME, PASSWORD)) {
            String key = option.getKey();
            StringValidationUtils.optionalNonBlank(arguments.get(key), key);
        }
        for (var option : List.of(DB_NAME, COLLECTION, COLLECTION_NAME, INDEX)) {
            String key = option.getKey();
            Object value = arguments.get(key);
            if (value != null) {
                checkIdentifier(key, value);
            }
        }
        // Resolve aliases before applying the collection default, without mutating the descriptor.
        if (!arguments.containsKey(COLLECTION.getKey())) {
            for (var alias : List.of(COLLECTION_NAME, INDEX)) {
                Object value = arguments.get(alias.getKey());
                if (value != null) {
                    arguments = new HashMap<>(arguments);
                    arguments.put(COLLECTION.getKey(), value);
                    break;
                }
            }
        }
        return new MilvusVectorStoreConfiguration(arguments);
    }

    private MilvusVectorStoreConfiguration(Map<String, Object> arguments) {
        super(arguments);
        if ((get(USERNAME) == null) != (get(PASSWORD) == null)) {
            throw new IllegalArgumentException("Supply username and password together.");
        }
        if (get(TOKEN) != null && get(USERNAME) != null) {
            throw new IllegalArgumentException("Use either token or username and password.");
        }

        endpoint = resolveEndpoint();
        validateFields(arguments);
        indexParams = checkedIndexParams(get(INDEX_PARAMS));
        Map<String, String> indexes = new LinkedHashMap<>();
        for (String key : MilvusVectorStore.DEFAULT_METADATA_INDEX_KEYS) {
            indexes.put(key, MilvusVectorStore.DEFAULT_METADATA_INDEX_CAST_TYPE);
        }
        addMetadataIndexes(indexes, get(METADATA_INDEX_KEYS), get(METADATA_INDEX_CAST_TYPES));
        metadataIndexes = Collections.unmodifiableMap(indexes);
    }

    private void validateFields(Map<String, Object> arguments) {
        Map<String, String> names = new HashMap<>();
        for (var option : FIELDS) {
            String key = option.getKey();
            String name = checkIdentifier(key, arguments.getOrDefault(key, get(option)));
            String previous = names.put(name, key);
            if (previous != null) {
                throw new IllegalArgumentException(
                        String.format(
                                "%s and %s must be distinct, both are %s", previous, key, name));
            }
        }
    }

    private static String checkIdentifier(String option, Object value) {
        if (!(value instanceof String) || !IDENTIFIER.matcher((String) value).matches()) {
            throw new IllegalArgumentException(
                    String.format("%s expects a Milvus identifier, got '%s'", option, value));
        }
        return (String) value;
    }

    /** Only options used by the current operation are read from per-call arguments. */
    <T> T get(ResourceOption<T> option, Map<String, Object> overrides) {
        String key = option.getKey();
        return overrides.containsKey(key) ? parse(option, overrides.get(key)) : get(option);
    }

    Map<String, Object> indexParams(Map<String, Object> overrides) {
        return overrides.containsKey(INDEX_PARAMS.getKey())
                ? checkedIndexParams(get(INDEX_PARAMS, overrides))
                : indexParams;
    }

    Map<String, String> metadataIndexes(Map<String, Object> overrides) {
        String keys = METADATA_INDEX_KEYS.getKey();
        String casts = METADATA_INDEX_CAST_TYPES.getKey();
        if (!overrides.containsKey(keys) && !overrides.containsKey(casts)) {
            return metadataIndexes;
        }
        Map<String, String> indexes = new LinkedHashMap<>(metadataIndexes);
        addMetadataIndexes(
                indexes,
                parse(METADATA_INDEX_KEYS, overrides.getOrDefault(keys, List.of())),
                parse(METADATA_INDEX_CAST_TYPES, overrides.getOrDefault(casts, Map.of())));
        return indexes;
    }

    /**
     * Adds top-level JSON keys and their cast types to the metadata path indexes.
     *
     * <p>Milvus recommends JSON keys made from letters, digits, and underscores. Keeping the
     * configurable index list to that subset also gives deterministic, valid index names.
     */
    private static void addMetadataIndexes(
            Map<String, String> indexes, List<?> keys, Map<?, ?> casts) {
        for (Object key : keys) {
            indexes.putIfAbsent(
                    checkIdentifier(METADATA_INDEX_KEYS.getKey(), key),
                    MilvusVectorStore.DEFAULT_METADATA_INDEX_CAST_TYPE);
        }
        casts.forEach(
                (key, value) ->
                        indexes.put(
                                checkIdentifier(METADATA_INDEX_CAST_TYPES.getKey(), key),
                                normalizeMetadataIndexCastType(value)));
    }

    private static Map<String, Object> checkedIndexParams(Map<?, ?> params) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : params.entrySet()) {
            if (!(entry.getKey() instanceof String) || entry.getValue() == null) {
                throw new IllegalArgumentException(
                        "index_params requires string keys and non-null values.");
            }
            String key = (String) entry.getKey();
            if (key.equals(METRIC_TYPE.getKey()) || key.equals(INDEX_TYPE.getKey())) {
                throw new IllegalArgumentException(
                        "Set " + key + " directly, outside index_params.");
            }
            result.put(key, entry.getValue());
        }
        return Collections.unmodifiableMap(result);
    }

    /** Normalizes Milvus JSON index cast types. */
    private static String normalizeMetadataIndexCastType(@Nullable Object value) {
        if (value == null) {
            return MilvusVectorStore.DEFAULT_METADATA_INDEX_CAST_TYPE;
        }
        String type =
                StringValidationUtils.requireNonBlank(value, METADATA_INDEX_CAST_TYPES.getKey())
                        .trim()
                        .toUpperCase(Locale.ROOT);
        if (!JSON_CAST_TYPES.contains(type)) {
            throw new IllegalArgumentException(
                    "metadata_index_cast_types: unsupported Milvus JSON cast type " + value);
        }
        return type;
    }

    private String resolveEndpoint() {
        String uri = get(URI);
        URI address;
        try {
            address = uri == null ? hostEndpoint(get(HOST), get(PORT)) : new URI(uri);
        } catch (URISyntaxException e) {
            // The parser's message may contain credentials from the input.
            throw new IllegalArgumentException("Invalid Milvus uri or host.");
        }
        String scheme = address.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme))
                || address.getHost() == null
                || address.getUserInfo() != null
                || address.getQuery() != null
                || address.getFragment() != null) {
            throw new IllegalArgumentException(
                    "uri or host: expected an HTTP(S) endpoint with an optional database path");
        }
        int port = address.getPort();
        if (port == 0 || port > 65535) {
            throw new IllegalArgumentException("uri or host: expected a port between 1 and 65535");
        }
        String path = address.getPath();
        if (path != null && path.length() > 1) {
            checkIdentifier("database in uri or host", path.substring(1));
        }
        return address.toString();
    }

    /** A full URL or a port embedded in host takes precedence over the separate port. */
    private static URI hostEndpoint(String host, int port) throws URISyntaxException {
        if (host.contains("://")) {
            return new URI(host);
        }
        URI address = new URI("http", host, null, null, null);
        return address.getPort() >= 0
                ? address
                : new URI("http", null, host, port, null, null, null);
    }
}
