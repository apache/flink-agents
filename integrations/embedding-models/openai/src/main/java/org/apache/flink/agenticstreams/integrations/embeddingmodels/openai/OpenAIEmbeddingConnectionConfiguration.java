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
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.time.Duration;
import java.util.Map;

/**
 * Initialization parameters for {@link OpenAIEmbeddingModelConnection}.
 *
 * <p>{@code timeout} accepts a {@link Duration}, a duration string such as {@code "30 s"} or {@code
 * "PT30S"}, or an integer number of milliseconds; it must be between 0 and {@code
 * Integer.MAX_VALUE} milliseconds, and 0 disables timeouts. {@code default_headers} and {@code
 * default_query} must map string names to string values; HTTP rules for header names and values are
 * left to the SDK.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class OpenAIEmbeddingConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OPENAI_CONNECTION;

    /** Largest accepted timeout, the largest whole-millisecond timeout the OpenAI SDK accepts. */
    static final Duration MAX_TIMEOUT = Duration.ofMillis(Integer.MAX_VALUE);

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description(
                            "OpenAI API key; must be non-blank. For an OpenAI-compatible server"
                                    + " without authentication, pass a placeholder such as"
                                    + " \"unused\".")
                    .build();

    public static final ResourceOption<String> BASE_URL =
            ResourceOption.builder("base_url", String.class)
                    .defaultValue("https://api.openai.com/v1")
                    .constraint(new NonBlank())
                    .description(
                            "http or https base URL of the OpenAI API or of an OpenAI-compatible"
                                    + " server.")
                    .build();

    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .defaultValue(Duration.ofSeconds(30))
                    .description(
                            "Timeout for each request attempt, from 0 to 2147483.647 seconds; 0"
                                    + " disables timeouts.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .defaultValue(3)
                    .constraint(NumericRange.atLeast(0))
                    .description("Retries the OpenAI SDK makes after a failed request attempt.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> DEFAULT_HEADERS =
            ResourceOption.builder(
                            "default_headers", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description(
                            "Extra HTTP headers for every request, such as OpenAI-Organization"
                                    + " and OpenAI-Project.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> DEFAULT_QUERY =
            ResourceOption.builder(
                            "default_query", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("URL query parameters for every request.")
                    .build();

    private OpenAIEmbeddingConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
        validateTimeout(get(TIMEOUT));
        validateStringMap(DEFAULT_HEADERS.getKey(), get(DEFAULT_HEADERS));
        validateStringMap(DEFAULT_QUERY.getKey(), get(DEFAULT_QUERY));
    }

    static void validateTimeout(Duration timeout) {
        if (timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException(
                    TIMEOUT.getKey()
                            + ": expected a duration from 0 ms to "
                            + Integer.MAX_VALUE
                            + " ms");
        }
    }

    static void validateStringMap(String key, Map<?, ?> values) {
        if (values != null) {
            values.forEach(
                    (name, value) -> {
                        if (!(name instanceof String) || !(value instanceof String)) {
                            throw new IllegalArgumentException(
                                    key + ": expected string names and values");
                        }
                    });
        }
    }

    static OpenAIEmbeddingConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        return new OpenAIEmbeddingConnectionConfiguration(arguments == null ? Map.of() : arguments);
    }
}
