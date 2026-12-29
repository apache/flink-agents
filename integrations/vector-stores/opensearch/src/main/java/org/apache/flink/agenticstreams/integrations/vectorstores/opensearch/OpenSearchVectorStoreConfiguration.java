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
package org.apache.flink.agenticstreams.integrations.vectorstores.opensearch;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStoreConfiguration;

import javax.annotation.Nullable;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Initialization parameters for {@link OpenSearchVectorStore}. */
@Experimental(since = ApiVersions.V1_0_0)
public final class OpenSearchVectorStoreConfiguration extends BaseVectorStoreConfiguration {
    public static final String RESOURCE_NAME = ResourceName.VectorStore.OPENSEARCH_VECTOR_STORE;

    /** The Amazon OpenSearch flavor behind the endpoint. */
    @Experimental(since = ApiVersions.V1_0_0)
    public enum ServiceType {
        SERVERLESS,
        DOMAIN
    }

    /** How requests are authenticated. */
    @Experimental(since = ApiVersions.V1_0_0)
    public enum Auth {
        IAM,
        BASIC
    }

    public static final ResourceOption<String> ENDPOINT =
            ResourceOption.builder("endpoint", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("OpenSearch HTTP or HTTPS endpoint with an optional path prefix.")
                    .build();
    public static final ResourceOption<String> INDEX =
            ResourceOption.builder("index", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("Index or alias to use when the caller omits the collection.")
                    .build();
    public static final ResourceOption<ServiceType> SERVICE_TYPE =
            ResourceOption.builder("service_type", ServiceType.class)
                    .defaultValue(ServiceType.SERVERLESS)
                    .description(
                            "SERVERLESS for OpenSearch Serverless, DOMAIN for OpenSearch Service domains.")
                    .build();
    public static final ResourceOption<Auth> AUTH =
            ResourceOption.builder("auth", Auth.class)
                    .defaultValue(Auth.IAM)
                    .description("IAM for SigV4 signing. BASIC requires service_type DOMAIN.")
                    .build();
    public static final ResourceOption<String> USERNAME =
            ResourceOption.builder("username", String.class)
                    .constraint(new NonBlank())
                    .description("User name for basic authentication.")
                    .build();
    public static final ResourceOption<String> PASSWORD =
            ResourceOption.builder("password", String.class)
                    .constraint(new NonBlank())
                    .description("Password for basic authentication.")
                    .build();
    public static final ResourceOption<String> REGION =
            ResourceOption.builder("region", String.class)
                    .defaultValue("us-east-1")
                    .constraint(new NonBlank())
                    .description("AWS region used to sign IAM requests.")
                    .build();
    public static final ResourceOption<String> VECTOR_FIELD =
            ResourceOption.builder("vector_field", String.class)
                    .defaultValue("embedding")
                    .constraint(new NonBlank())
                    .description("knn_vector field for embeddings.")
                    .build();
    public static final ResourceOption<String> CONTENT_FIELD =
            ResourceOption.builder("content_field", String.class)
                    .defaultValue("content")
                    .constraint(new NonBlank())
                    .description("Text field for document content.")
                    .build();
    public static final ResourceOption<Integer> DIMS =
            ResourceOption.builder("dims", Integer.class)
                    .defaultValue(1024)
                    .constraint(NumericRange.atLeast(1))
                    .description("Embedding dimension for new indexes.")
                    .build();
    public static final ResourceOption<Integer> MAX_BULK_MB =
            ResourceOption.builder("max_bulk_mb", Integer.class)
                    .defaultValue(5)
                    .constraint(NumericRange.atLeast(1))
                    .description("Bulk request size in MB at which a write is split.")
                    .build();

    // Matches names that OpenSearch rejects and names with a percent sign, which would start an
    // escape in the unencoded request path. Uppercase is allowed because aliases permit it.
    private static final Pattern INVALID_INDEX =
            Pattern.compile("^\\.{1,2}$|^[-_+]|[\\\\/*?\"<>| ,#:%]");

    private final String endpoint;

    OpenSearchVectorStoreConfiguration(@Nullable Map<String, Object> arguments) {
        super(arguments);
        endpoint = normalizeEndpoint(get(ENDPOINT));
        validateIndex(get(INDEX));
        validateAuth();
        validateFields();
    }

    /** Returns the endpoint without trailing slashes, ready to be joined with a request path. */
    String endpoint() {
        return endpoint;
    }

    static String validateIndex(String index) {
        Objects.requireNonNull(index, "name");
        if (index.isBlank() || INVALID_INDEX.matcher(index).find()) {
            throw new IllegalArgumentException("index: expected an OpenSearch index or alias name");
        }
        try {
            new URI("/" + index);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(
                    "index: contains a character that is not allowed in a URI path", e);
        }
        return index;
    }

    private void validateAuth() {
        if (get(AUTH) == Auth.IAM) {
            if (get(USERNAME) != null || get(PASSWORD) != null) {
                throw new IllegalArgumentException("username and password require auth: basic");
            }
            return;
        }
        if (get(USERNAME) == null || get(PASSWORD) == null) {
            throw new IllegalArgumentException("auth: basic requires username and password");
        }
        if (get(SERVICE_TYPE) != ServiceType.DOMAIN) {
            throw new IllegalArgumentException("auth: basic requires service_type: domain");
        }
    }

    private void validateFields() {
        String vector = get(VECTOR_FIELD);
        String content = get(CONTENT_FIELD);
        // Documents always store their metadata under this fixed field.
        String metadata = "metadata";
        if (vector.equals(content) || vector.equals(metadata) || content.equals(metadata)) {
            throw new IllegalArgumentException(
                    "vector_field and content_field must differ from each other and from metadata");
        }
    }

    private static String normalizeEndpoint(String value) {
        URI address;
        try {
            address = new URI(value);
        } catch (URISyntaxException e) {
            // The parser's message may contain credentials from the input.
            throw new IllegalArgumentException("endpoint: expected an HTTP(S) URL");
        }
        String scheme = address.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                || address.getHost() == null
                || address.getUserInfo() != null
                || address.getQuery() != null
                || address.getFragment() != null) {
            throw new IllegalArgumentException(
                    "endpoint: expected an HTTP(S) URL without credentials, query or fragment");
        }
        return value.replaceAll("/+$", "");
    }
}
