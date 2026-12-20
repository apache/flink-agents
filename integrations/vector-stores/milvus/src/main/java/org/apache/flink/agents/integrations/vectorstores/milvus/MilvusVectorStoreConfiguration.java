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

import com.google.gson.JsonObject;
import io.milvus.common.utils.JsonUtils;
import io.milvus.param.Constant;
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
                    .defaultValue("http://localhost:19530")
                    .description("Milvus HTTP or HTTPS endpoint with an optional database path.")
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

    public static final ResourceOption<String> COLLECTION =
            ResourceOption.builder("collection", String.class)
                    .defaultValue(MilvusVectorStore.DEFAULT_COLLECTION)
                    .description("Default Milvus collection name.")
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

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> INDEX_PARAMS =
            ResourceOption.builder(
                            "index_params", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "Additional Milvus vector index parameters, excluding index_type and metric_type.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> SEARCH_PARAMS =
            ResourceOption.builder(
                            "search_params", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "Default search parameters such as nprobe or ef, excluding metric_type. A query can replace the entire map.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> METADATA_INDEX_CAST_TYPES =
            ResourceOption.builder(
                            "metadata_index_cast_types",
                            (Class<Map<String, String>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "Top-level metadata keys to index and their JSON cast types. Entries extend or override the built-in indexes.")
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

    // The SDK writes these entries separately when it builds the search request.
    private static final Set<String> SEARCH_REQUEST_KEYS =
            Set.of(Constant.TOP_K, Constant.VECTOR_FIELD, Constant.PARAMS);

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

    private final Map<String, String> metadataIndexes;

    MilvusVectorStoreConfiguration(@Nullable Map<String, Object> arguments) {
        super(normalize(arguments));
        if ((get(USERNAME) == null) != (get(PASSWORD) == null)) {
            throw new IllegalArgumentException("Supply username and password together.");
        }
        if (get(TOKEN) != null && get(USERNAME) != null) {
            throw new IllegalArgumentException("Use either token or username and password.");
        }

        validateUri(get(URI));
        if (get(SEARCH_PARAMS).containsKey(METRIC_TYPE.getKey())) {
            throw new IllegalArgumentException(
                    "Set search_params.metric_type only on individual queries.");
        }

        Map<String, String> indexes = new LinkedHashMap<>();
        for (String key : MilvusVectorStore.DEFAULT_METADATA_INDEX_KEYS) {
            indexes.put(key, MilvusVectorStore.DEFAULT_METADATA_INDEX_CAST_TYPE);
        }
        addMetadataIndexes(indexes, get(METADATA_INDEX_CAST_TYPES));
        metadataIndexes = Collections.unmodifiableMap(indexes);
    }

    private static Map<String, Object> normalize(@Nullable Map<String, Object> arguments) {
        if (arguments == null) {
            return Map.of();
        }
        // Check the original values before ResourceConfiguration converts them to strings.
        for (var option : List.of(EMBEDDING_MODEL, URI, TOKEN, USERNAME, PASSWORD)) {
            String key = option.getKey();
            StringValidationUtils.optionalNonBlank(arguments.get(key), key);
        }
        checkIdentifier(
                COLLECTION.getKey(),
                arguments.getOrDefault(COLLECTION.getKey(), COLLECTION.getDefaultValue()));
        validateFields(arguments);
        Map<String, Object> values = new HashMap<>(arguments);
        for (var option : List.of(INDEX_PARAMS, SEARCH_PARAMS)) {
            Object raw = arguments.get(option.getKey());
            if (raw instanceof Map) {
                values.put(
                        option.getKey(),
                        Collections.unmodifiableMap(copyParams(option, (Map<?, ?>) raw)));
            }
        }
        return values;
    }

    private static void validateFields(Map<String, Object> arguments) {
        Map<String, String> names = new HashMap<>();
        for (var option : List.of(ID_FIELD, CONTENT_FIELD, METADATA_FIELD, VECTOR_FIELD)) {
            String key = option.getKey();
            String name =
                    checkIdentifier(key, arguments.getOrDefault(key, option.getDefaultValue()));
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

    /** A query can replace the defaults. Extracting its metric must not change the caller's map. */
    Map<String, Object> searchParams(Map<String, Object> overrides) {
        Object value = overrides.get(SEARCH_PARAMS.getKey());
        Map<?, ?> params =
                value instanceof JsonObject
                        ? JsonUtils.fromJson((JsonObject) value, Map.class)
                        : get(SEARCH_PARAMS, overrides);
        return copyParams(SEARCH_PARAMS, params);
    }

    Map<String, Object> indexParams(Map<String, Object> overrides) {
        return overrides.containsKey(INDEX_PARAMS.getKey())
                ? copyParams(INDEX_PARAMS, get(INDEX_PARAMS, overrides))
                : get(INDEX_PARAMS);
    }

    Map<String, String> metadataIndexes(Map<String, Object> overrides) {
        if (!overrides.containsKey(METADATA_INDEX_CAST_TYPES.getKey())) {
            return metadataIndexes;
        }
        Map<String, String> indexes = new LinkedHashMap<>(metadataIndexes);
        addMetadataIndexes(indexes, get(METADATA_INDEX_CAST_TYPES, overrides));
        return indexes;
    }

    /**
     * Adds top-level JSON keys and their cast types to the metadata path indexes.
     *
     * <p>Milvus recommends JSON keys made from letters, digits, and underscores. Keeping the
     * configurable index list to that subset also gives deterministic, valid index names.
     */
    private static void addMetadataIndexes(Map<String, String> indexes, Map<?, ?> casts) {
        String option = METADATA_INDEX_CAST_TYPES.getKey();
        for (var entry : casts.entrySet()) {
            String key = checkIdentifier(option, entry.getKey());
            String type =
                    StringValidationUtils.requireNonBlank(entry.getValue(), option)
                            .trim()
                            .toUpperCase(Locale.ROOT);
            if (!JSON_CAST_TYPES.contains(type)) {
                throw new IllegalArgumentException(
                        "metadata_index_cast_types: unsupported Milvus JSON cast type " + type);
            }
            indexes.put(key, type);
        }
    }

    private static Map<String, Object> copyParams(
            ResourceOption<Map<String, Object>> option, Map<?, ?> params) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (var entry : params.entrySet()) {
            String key =
                    StringValidationUtils.requireNonBlank(entry.getKey(), option.getKey() + " key");
            if (entry.getValue() == null) {
                throw new IllegalArgumentException(
                        option.getKey() + "." + key + " must not be null.");
            }
            if (option == INDEX_PARAMS
                    && (key.equals(METRIC_TYPE.getKey()) || key.equals(INDEX_TYPE.getKey()))) {
                throw new IllegalArgumentException(
                        "Set " + key + " directly, outside index_params.");
            }
            if (option == SEARCH_PARAMS && SEARCH_REQUEST_KEYS.contains(key)) {
                throw new IllegalArgumentException("search_params cannot override " + key);
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static void validateUri(String uri) {
        URI address;
        try {
            address = new URI(uri);
        } catch (URISyntaxException e) {
            // The parser's message may contain credentials from the input.
            throw new IllegalArgumentException("Invalid Milvus uri.");
        }
        String scheme = address.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme))
                || address.getHost() == null
                || address.getUserInfo() != null
                || address.getQuery() != null
                || address.getFragment() != null) {
            throw new IllegalArgumentException(
                    "uri: expected an HTTP(S) endpoint with an optional database path");
        }
        int port = address.getPort();
        if (port == 0 || port > 65535) {
            throw new IllegalArgumentException("uri: expected a port between 1 and 65535");
        }
        String path = address.getPath();
        if (path != null && path.length() > 1) {
            checkIdentifier("database in uri", path.substring(1));
        }
    }
}
