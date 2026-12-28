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

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStoreConfiguration;
import org.apache.http.HttpHost;

import javax.annotation.Nullable;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Initialization parameters for {@link ElasticsearchVectorStore}. */
@Experimental(since = ApiVersions.V1_0_0)
public final class ElasticsearchVectorStoreConfiguration extends BaseVectorStoreConfiguration {
    public static final String RESOURCE_NAME = ResourceName.VectorStore.ELASTICSEARCH_VECTOR_STORE;
    static final int MAX_CANDIDATES = 10_000;

    public static final ResourceOption<String> INDEX =
            ResourceOption.builder("index", String.class)
                    .constraint(new NonBlank())
                    .description(
                            "Default index or alias when the operation does not specify a collection.")
                    .build();
    public static final ResourceOption<String> VECTOR_FIELD =
            ResourceOption.builder("vector_field", String.class)
                    .defaultValue(ElasticsearchVectorStore.DEFAULT_VECTOR_FIELD)
                    .constraint(new NonBlank())
                    .description("Dense vector field used for indexing and kNN search.")
                    .build();
    public static final ResourceOption<String> CONTENT_FIELD =
            ResourceOption.builder("content_field", String.class)
                    .defaultValue(ElasticsearchVectorStore.DEFAULT_CONTENT_FIELD)
                    .constraint(new NonBlank())
                    .description("Field holding document text.")
                    .build();
    public static final ResourceOption<String> METADATA_FIELD =
            ResourceOption.builder("metadata_field", String.class)
                    .defaultValue(ElasticsearchVectorStore.DEFAULT_METADATA_FIELD)
                    .constraint(new NonBlank())
                    .description("Object field holding document metadata.")
                    .build();
    public static final ResourceOption<Boolean> STORE_IN_CONTENT_FIELD =
            ResourceOption.builder("store_in_content_field", Boolean.class)
                    .defaultValue(true)
                    .description(
                            "Read content from the content field instead of the document source.")
                    .build();
    public static final ResourceOption<Integer> DIMS =
            ResourceOption.builder("dims", Integer.class)
                    .defaultValue(ElasticsearchVectorStore.DEFAULT_DIMENSION)
                    .constraint(NumericRange.atLeast(1))
                    .description("Vector dimensions when creating an index.")
                    .build();
    public static final ResourceOption<Integer> K =
            ResourceOption.builder("k", Integer.class)
                    .constraint(NumericRange.closed(1, MAX_CANDIDATES))
                    .description("Nearest neighbors to consider. Defaults to the query limit.")
                    .build();
    public static final ResourceOption<Integer> NUM_CANDIDATES =
            ResourceOption.builder("num_candidates", Integer.class)
                    .constraint(NumericRange.closed(1, MAX_CANDIDATES))
                    .description(
                            "Candidates per shard. Defaults to twice k, bounded to [100, 10000].")
                    .build();
    public static final ResourceOption<String> FILTER_QUERY =
            ResourceOption.builder("filter_query", String.class)
                    .constraint(new NonBlank())
                    .description("Raw Elasticsearch filter query in JSON for kNN searches.")
                    .build();
    public static final ResourceOption<String> HOST =
            ResourceOption.builder("host", String.class)
                    .constraint(new NonBlank())
                    .description(
                            "Single HTTP(S) endpoint. Defaults to http://localhost:9200 if hosts is also omitted.")
                    .build();
    public static final ResourceOption<String> HOSTS =
            ResourceOption.builder("hosts", String.class)
                    .constraint(new NonBlank())
                    .description("Comma-separated HTTP(S) endpoints. Mutually exclusive with host.")
                    .build();
    public static final ResourceOption<String> USERNAME =
            ResourceOption.builder("username", String.class)
                    .constraint(new NonBlank())
                    .description("Basic authentication username. Requires password.")
                    .build();
    public static final ResourceOption<String> PASSWORD =
            ResourceOption.builder("password", String.class)
                    .constraint(new NonBlank())
                    .description("Basic authentication password. Requires username.")
                    .build();
    public static final ResourceOption<String> API_KEY_BASE64 =
            ResourceOption.builder("api_key_base64", String.class)
                    .constraint(new NonBlank())
                    .description("Base64-encoded API key as supplied by Elasticsearch.")
                    .build();
    public static final ResourceOption<String> API_KEY_ID =
            ResourceOption.builder("api_key_id", String.class)
                    .constraint(new NonBlank())
                    .description("API key ID. Requires api_key_secret.")
                    .build();
    public static final ResourceOption<String> API_KEY_SECRET =
            ResourceOption.builder("api_key_secret", String.class)
                    .constraint(new NonBlank())
                    .description("API key secret. Requires api_key_id.")
                    .build();

    private static final Pattern SERVICE_ALIAS =
            Pattern.compile("([a-zA-Z0-9_-]+(?:\\.[a-zA-Z0-9_-]+)*)(?::([0-9]{1,5}))?");

    private static final Pattern INVALID_INDEX =
            Pattern.compile("^\\.{1,2}$|^[-_+]|[\\\\/*?\"<>|\\s,%#:]");

    private final HttpHost[] endpoints;

    ElasticsearchVectorStoreConfiguration(@Nullable Map<String, Object> arguments) {
        super(arguments);
        if (get(INDEX) != null) {
            validateIndex(get(INDEX));
        }
        String vector = get(VECTOR_FIELD);
        String content = get(CONTENT_FIELD);
        String metadata = get(METADATA_FIELD);
        if (vector.equals(content) || vector.equals(metadata) || content.equals(metadata)) {
            throw new IllegalArgumentException(
                    "vector_field, content_field and metadata_field must be distinct");
        }
        validateCandidates(get(K), get(NUM_CANDIDATES));
        validateAuth();
        endpoints = parseHosts();
    }

    static void validateIndex(@Nullable String index) {
        if (index == null || index.isBlank() || INVALID_INDEX.matcher(index).find()) {
            throw new IllegalArgumentException("index: expected a single index or alias name");
        }
    }

    static void validateCandidates(@Nullable Integer k, @Nullable Integer candidates) {
        if (k != null && candidates != null && candidates < k) {
            throw new IllegalArgumentException("num_candidates must be greater than or equal to k");
        }
    }

    private void validateAuth() {
        boolean basic = get(USERNAME) != null;
        boolean pair = get(API_KEY_ID) != null;
        if (basic != (get(PASSWORD) != null)) {
            throw new IllegalArgumentException("username and password must be provided together");
        }
        if (pair != (get(API_KEY_SECRET) != null)) {
            throw new IllegalArgumentException(
                    "api_key_id and api_key_secret must be provided together");
        }
        if ((basic && pair) || ((basic || pair) && get(API_KEY_BASE64) != null)) {
            throw new IllegalArgumentException(
                    "Choose one of username/password, api_key_base64 or api_key_id/api_key_secret");
        }
        String encoded = get(API_KEY_BASE64);
        if (encoded != null) {
            try {
                Base64.getDecoder().decode(encoded);
            } catch (IllegalArgumentException ignored) {
                throw new IllegalArgumentException(
                        "api_key_base64: expected a Base64-encoded API key");
            }
        }
    }

    HttpHost[] httpHosts() {
        return endpoints.clone();
    }

    private HttpHost[] parseHosts() {
        String host = get(HOST);
        String hosts = get(HOSTS);
        if (host != null && hosts != null) {
            throw new IllegalArgumentException("host and hosts are mutually exclusive");
        }
        if (hosts == null) {
            return new HttpHost[] {
                parseHost(host == null ? "http://localhost:9200" : host, HOST.getKey())
            };
        }
        String[] values = hosts.split(",", -1);
        HttpHost[] endpoints = new HttpHost[values.length];
        for (int i = 0; i < values.length; i++) {
            endpoints[i] = parseHost(values[i].trim(), HOSTS.getKey());
        }
        return endpoints;
    }

    private static HttpHost parseHost(String raw, String key) {
        try {
            URI uri = new URI(raw.contains("://") ? raw : "http://" + raw);
            String host = uri.getHost();
            int port = uri.getPort();
            String authority = uri.getRawAuthority();
            // URI treats service aliases like es_local as registry authorities and
            // returns neither host nor port. Match the entire authority to exclude credentials.
            if (host == null && authority != null && authority.contains("_")) {
                Matcher alias = SERVICE_ALIAS.matcher(authority);
                if (alias.matches()) {
                    host = alias.group(1);
                    port = alias.group(2) == null ? -1 : Integer.parseInt(alias.group(2));
                }
            }
            if (("http".equalsIgnoreCase(uri.getScheme())
                            || "https".equalsIgnoreCase(uri.getScheme()))
                    && host != null
                    && uri.getUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                    && !authority.endsWith(":")
                    && port != 0
                    && port <= 65535) {
                return new HttpHost(host, port, uri.getScheme());
            }
        } catch (URISyntaxException ignored) {
            // URI exceptions include the supplied value, which may contain credentials.
        }
        throw new IllegalArgumentException(
                key + ": expected an HTTP(S) host with an optional port");
    }
}
