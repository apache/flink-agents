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

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStoreConfiguration;
import org.apache.flink.agenticstreams.integrations.vectorstores.pgvector.PgVectorVectorStore.IndexType;
import org.apache.flink.agenticstreams.integrations.vectorstores.pgvector.PgVectorVectorStore.IterativeScan;
import org.apache.flink.agenticstreams.integrations.vectorstores.pgvector.PgVectorVectorStore.MetricType;
import org.postgresql.ds.PGSimpleDataSource;

import javax.annotation.Nullable;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.apache.flink.agenticstreams.integrations.vectorstores.pgvector.PgVectorVectorStore.identifier;

/** Initialization parameters for {@link PgVectorVectorStore}. */
@Experimental(since = ApiVersions.V1_0_0)
public final class PgVectorVectorStoreConfiguration extends BaseVectorStoreConfiguration {
    public static final String RESOURCE_NAME = ResourceName.VectorStore.PGVECTOR_VECTOR_STORE;
    public static final ResourceOption<String> URI =
            ResourceOption.builder("uri", String.class)
                    .defaultValue(PgVectorVectorStore.DEFAULT_URI)
                    .constraint(new NonBlank())
                    .description("PostgreSQL JDBC URL.")
                    .build();
    public static final ResourceOption<String> USERNAME =
            ResourceOption.builder("username", String.class)
                    .constraint(new NonBlank())
                    .description("Database user. Overrides the user in the JDBC URL.")
                    .build();
    public static final ResourceOption<String> PASSWORD =
            ResourceOption.builder("password", String.class)
                    .description("Database password. Overrides the password in the JDBC URL.")
                    .build();
    public static final ResourceOption<Integer> CONNECT_TIMEOUT_S =
            ResourceOption.builder("connect_timeout_s", Integer.class)
                    .constraint(NumericRange.atLeast(0))
                    .description(
                            "Connection and login timeout in seconds. Zero disables the timeout.")
                    .build();
    public static final ResourceOption<Integer> SOCKET_TIMEOUT_S =
            ResourceOption.builder("socket_timeout_s", Integer.class)
                    .constraint(NumericRange.atLeast(0))
                    .description("Socket read timeout in seconds. Zero disables the timeout.")
                    .build();
    public static final ResourceOption<String> SCHEMA =
            ResourceOption.builder("schema", String.class)
                    .defaultValue(PgVectorVectorStore.DEFAULT_SCHEMA)
                    .constraint(new NonBlank())
                    .description("PostgreSQL schema containing the collection tables.")
                    .build();
    public static final ResourceOption<String> COLLECTION =
            ResourceOption.builder("collection", String.class)
                    .defaultValue(PgVectorVectorStore.DEFAULT_COLLECTION)
                    .constraint(new NonBlank())
                    .description("Default table when an operation omits the collection.")
                    .build();
    public static final ResourceOption<String> ID_FIELD =
            ResourceOption.builder("id_field", String.class)
                    .defaultValue(PgVectorVectorStore.DEFAULT_ID_FIELD)
                    .constraint(new NonBlank())
                    .description("Text primary key column.")
                    .build();
    public static final ResourceOption<String> CONTENT_FIELD =
            ResourceOption.builder("content_field", String.class)
                    .defaultValue(PgVectorVectorStore.DEFAULT_CONTENT_FIELD)
                    .constraint(new NonBlank())
                    .description("Document content column.")
                    .build();
    public static final ResourceOption<String> METADATA_FIELD =
            ResourceOption.builder("metadata_field", String.class)
                    .defaultValue(PgVectorVectorStore.DEFAULT_METADATA_FIELD)
                    .constraint(new NonBlank())
                    .description("JSONB metadata column.")
                    .build();
    public static final ResourceOption<String> VECTOR_FIELD =
            ResourceOption.builder("vector_field", String.class)
                    .defaultValue(PgVectorVectorStore.DEFAULT_VECTOR_FIELD)
                    .constraint(new NonBlank())
                    .description("Embedding vector column.")
                    .build();
    public static final ResourceOption<Integer> DIMS =
            ResourceOption.builder("dims", Integer.class)
                    .defaultValue(PgVectorVectorStore.DEFAULT_DIMENSION)
                    .constraint(NumericRange.atLeast(1))
                    .description("Vector dimensions for new tables.")
                    .build();
    public static final ResourceOption<MetricType> METRIC_TYPE =
            ResourceOption.builder("metric_type", MetricType.class)
                    .defaultValue(MetricType.COSINE)
                    .description("Distance metric for new indexes and similarity queries.")
                    .build();
    public static final ResourceOption<IndexType> INDEX_TYPE =
            ResourceOption.builder("index_type", IndexType.class)
                    .defaultValue(IndexType.HNSW)
                    .description("Vector index for new tables. NONE disables indexing.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> INDEX_PARAMS =
            ResourceOption.builder(
                            "index_params", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "Index storage parameters such as m and ef_construction for HNSW or lists for IVFFlat.")
                    .build();

    public static final ResourceOption<Boolean> CREATE_EXTENSION =
            ResourceOption.builder("create_extension", Boolean.class)
                    .defaultValue(true)
                    .description(
                            "Run CREATE EXTENSION IF NOT EXISTS vector before creating a table.")
                    .build();
    public static final ResourceOption<IterativeScan> ITERATIVE_SCAN =
            ResourceOption.builder("iterative_scan", IterativeScan.class)
                    .defaultValue(IterativeScan.RELAXED_ORDER)
                    .description("Iterative index scan mode for queries on pgvector 0.8 or later.")
                    .build();

    private static final Pattern INDEX_PARAM_VALUE = Pattern.compile("[A-Za-z0-9_]+");

    PgVectorVectorStoreConfiguration(@Nullable Map<String, Object> arguments) {
        super(normalize(arguments));
        if (!get(URI).startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException(
                    "uri must be a PostgreSQL JDBC URL starting with jdbc:postgresql:");
        }
        identifier(SCHEMA.getKey(), get(SCHEMA));
        identifier(COLLECTION.getKey(), get(COLLECTION));
        Map<String, String> columns = new HashMap<>();
        for (var option : List.of(ID_FIELD, CONTENT_FIELD, METADATA_FIELD, VECTOR_FIELD)) {
            String name = identifier(option.getKey(), get(option));
            String previous = columns.put(name, option.getKey());
            if (previous != null) {
                throw new IllegalArgumentException(
                        previous + " and " + option.getKey() + " must be distinct.");
            }
        }
        indexedColumn(METADATA_FIELD.getKey(), get(METADATA_FIELD));
        indexedColumn(VECTOR_FIELD.getKey(), get(VECTOR_FIELD));
    }

    @Nullable
    private static Map<String, Object> normalize(@Nullable Map<String, Object> arguments) {
        if (arguments == null || !(arguments.get(INDEX_PARAMS.getKey()) instanceof Map)) {
            return arguments;
        }
        Map<String, Object> copy = new HashMap<>(arguments);
        copy.put(
                INDEX_PARAMS.getKey(),
                validateIndexParams((Map<?, ?>) arguments.get(INDEX_PARAMS.getKey())));
        return copy;
    }

    <T> T get(ResourceOption<T> option, Map<String, Object> overrides) {
        String key = option.getKey();
        return overrides.containsKey(key) ? parse(option, overrides.get(key)) : get(option);
    }

    Map<String, Object> indexParams(Map<String, Object> overrides) {
        return overrides.containsKey(INDEX_PARAMS.getKey())
                ? validateIndexParams(parse(INDEX_PARAMS, overrides.get(INDEX_PARAMS.getKey())))
                : get(INDEX_PARAMS);
    }

    PGSimpleDataSource createDataSource() {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(get(URI));
        if (get(USERNAME) != null) {
            source.setUser(get(USERNAME));
        }
        if (get(PASSWORD) != null) {
            source.setPassword(get(PASSWORD));
        }
        // Only explicit arguments override what the URL (or the driver default) says.
        if (get(CONNECT_TIMEOUT_S) != null) {
            source.setConnectTimeout(get(CONNECT_TIMEOUT_S));
            source.setLoginTimeout(get(CONNECT_TIMEOUT_S));
        }
        if (get(SOCKET_TIMEOUT_S) != null) {
            source.setSocketTimeout(get(SOCKET_TIMEOUT_S));
        }
        return source;
    }

    /** Validates that an indexed column name leaves room for a unique index name. */
    private static void indexedColumn(String argumentName, String value) {
        if (value.length() > PgVectorVectorStore.MAX_INDEXED_COLUMN_LENGTH) {
            throw new IllegalArgumentException(
                    argumentName
                            + " must be at most "
                            + PgVectorVectorStore.MAX_INDEXED_COLUMN_LENGTH
                            + " characters so that its index name fits the PostgreSQL identifier"
                            + " limit, got "
                            + value.length()
                            + ": "
                            + value);
        }
    }

    /**
     * Validates index storage parameters: keys are identifiers and values are integers (integral
     * floating-point numbers such as YAML {@code 16.0} are normalized) or simple word tokens, so
     * they can be rendered into DDL without quoting.
     */
    private static Map<String, Object> validateIndexParams(Map<?, ?> raw) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String)) {
                throw new IllegalArgumentException("index_params keys must be SQL identifiers.");
            }
            String key = identifier("index_params key", (String) entry.getKey());
            Object value = entry.getValue();
            if (value instanceof Number) {
                try {
                    params.put(key, new BigDecimal(value.toString()).longValueExact());
                } catch (NumberFormatException | ArithmeticException e) {
                    throw new IllegalArgumentException(
                            "index_params value for '" + key + "' must be a 64-bit integer.");
                }
                continue;
            }
            String text = String.valueOf(value);
            if (value == null || !INDEX_PARAM_VALUE.matcher(text).matches()) {
                throw new IllegalArgumentException(
                        "index_params value for '"
                                + key
                                + "' must be an integer or a plain word, got: "
                                + text);
            }
            params.put(key, text);
        }
        return Collections.unmodifiableMap(params);
    }
}
