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

package org.apache.flink.agenticstreams.integrations.embeddingmodels.openai;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Initialization parameters for {@link OpenAIEmbeddingModelSetup}. Entries of {@code
 * additional_kwargs} override named parameters before validation. Other entries, such as {@code
 * user}, are request body properties.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class OpenAIEmbeddingSetupConfiguration extends BaseEmbeddingModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OPENAI_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("OpenAI embedding model name, such as text-embedding-3-small.")
                    .build();

    public static final ResourceOption<String> ENCODING_FORMAT =
            ResourceOption.builder("encoding_format", String.class)
                    .defaultValue("float")
                    .constraint(new AllowedValues<>(Set.of("float", "base64")))
                    .description(
                            "Format OpenAI returns the embeddings in: float or base64; base64"
                                    + " responses are decoded.")
                    .build();

    public static final ResourceOption<Integer> DIMENSIONS =
            ResourceOption.builder("dimensions", Integer.class)
                    .constraint(NumericRange.atLeast(1))
                    .description(
                            "Number of dimensions of the output embeddings; omitted uses the"
                                    + " model default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> EXTRA_HEADERS =
            ResourceOption.builder(
                            "extra_headers", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("HTTP headers that override connection defaults.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> EXTRA_QUERY =
            ResourceOption.builder("extra_query", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("URL query parameters that override matching connection defaults.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .description("Override the connection timeout. Zero disables timeouts.")
                    .build();

    private OpenAIEmbeddingSetupConfiguration(Map<String, Object> arguments) {
        super(
                arguments,
                List.of(MODEL, ENCODING_FORMAT, DIMENSIONS, EXTRA_HEADERS, EXTRA_QUERY, TIMEOUT));
        OpenAIEmbeddingModelConnection.rejectConnectionOptions(get(ADDITIONAL_KWARGS));
        validateRequestOptions(get(EXTRA_HEADERS), get(EXTRA_QUERY), get(TIMEOUT));
    }

    static OpenAIEmbeddingSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new OpenAIEmbeddingSetupConfiguration(arguments == null ? Map.of() : arguments);
    }

    @Override
    @Experimental(since = ApiVersions.V1_0_0)
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        Map<String, Object> overrides = super.parseParameters(arguments);
        OpenAIEmbeddingModelConnection.rejectConnectionOptions(overrides);
        validateRequestOptions(
                (Map<?, ?>) overrides.get(EXTRA_HEADERS.getKey()),
                (Map<?, ?>) overrides.get(EXTRA_QUERY.getKey()),
                (Duration) overrides.get(TIMEOUT.getKey()));
        return overrides;
    }

    private static void validateRequestOptions(
            Map<?, ?> headers, Map<?, ?> query, Duration timeout) {
        OpenAIEmbeddingConnectionConfiguration.validateStringMap(EXTRA_HEADERS.getKey(), headers);
        OpenAIEmbeddingConnectionConfiguration.validateStringMap(EXTRA_QUERY.getKey(), query);
        if (timeout != null) {
            OpenAIEmbeddingConnectionConfiguration.validateTimeout(timeout);
        }
    }
}
