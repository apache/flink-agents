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

package org.apache.flink.agents.integrations.embeddingmodels.openai;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.utils.StringValidationUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Initialization parameters for {@link OpenAIEmbeddingModelConnection}.
 *
 * <p>{@code timeout} accepts a {@link Duration}, a duration string such as {@code "30 s"} or {@code
 * "PT30S"}, or an integer number of milliseconds; it must be between 0 and {@code
 * Integer.MAX_VALUE} milliseconds, and 0 disables timeouts. {@code default_headers} must map string
 * names to string values made of printable ASCII characters or tabs; values must not start or end
 * with a space or tab.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class OpenAIEmbeddingConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OPENAI_CONNECTION;

    /** Largest accepted timeout, the largest whole-millisecond timeout the OpenAI SDK accepts. */
    static final Duration MAX_TIMEOUT = Duration.ofMillis(Integer.MAX_VALUE);

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .required()
                    .description(
                            "OpenAI API key; must be non-blank. For an OpenAI-compatible server"
                                    + " without authentication, pass a placeholder such as"
                                    + " \"unused\".")
                    .build();

    public static final ResourceOption<String> BASE_URL =
            ResourceOption.builder("base_url", String.class)
                    .defaultValue("https://api.openai.com/v1")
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

    private OpenAIEmbeddingConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
        Duration timeout = get(TIMEOUT);
        if (timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException(
                    TIMEOUT.getKey()
                            + ": expected a duration from 0 ms to "
                            + Integer.MAX_VALUE
                            + " ms");
        }
        Map<?, ?> headers = get(DEFAULT_HEADERS);
        if (headers != null) {
            headers.forEach(
                    (name, value) -> {
                        if (!(name instanceof String) || !(value instanceof String)) {
                            throw new IllegalArgumentException(
                                    "default_headers: expected string names and values");
                        }
                        String text = (String) value;
                        if (!text.isEmpty()
                                && (isSpaceOrTab(text.charAt(0))
                                        || isSpaceOrTab(text.charAt(text.length() - 1)))) {
                            throw invalidHeaders();
                        }
                        checkHeaderText((String) name);
                        checkHeaderText(text);
                    });
        }
    }

    // The HTTP client rejects other characters on first use and echoes the header value.
    private static void checkHeaderText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\t' && (c < ' ' || c > '~')) {
                throw invalidHeaders();
            }
        }
    }

    // The HTTP clients trim (Java) or reject (Python) such values; reject them in both.
    private static boolean isSpaceOrTab(char c) {
        return c == ' ' || c == '\t';
    }

    private static IllegalArgumentException invalidHeaders() {
        return new IllegalArgumentException(
                DEFAULT_HEADERS.getKey()
                        + ": HTTP header names and values must contain only printable ASCII"
                        + " characters or tabs, and values must not start or end with a space or"
                        + " tab.");
    }

    static OpenAIEmbeddingConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        if (arguments == null) {
            arguments = Map.of();
        }
        for (ResourceOption<String> option : List.of(API_KEY, BASE_URL)) {
            StringValidationUtils.optionalNonBlank(arguments.get(option.getKey()), option.getKey());
        }
        return new OpenAIEmbeddingConnectionConfiguration(arguments);
    }
}
