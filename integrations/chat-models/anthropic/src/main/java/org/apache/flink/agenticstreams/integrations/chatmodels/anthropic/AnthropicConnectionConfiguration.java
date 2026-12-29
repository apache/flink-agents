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
package org.apache.flink.agenticstreams.integrations.chatmodels.anthropic;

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
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Initialization parameters for {@link AnthropicChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class AnthropicConnectionConfiguration extends ResourceConfiguration {
    private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]+");

    public static final String RESOURCE_NAME = ResourceName.ChatModel.ANTHROPIC_CONNECTION;

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("Non-blank Anthropic API key.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<String> BASE_URL =
            ResourceOption.builder("base_url", String.class)
                    .constraint(new NonBlank())
                    .description("Base URL for this Anthropic client. Omit to use the SDK default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> DEFAULT_HEADERS =
            ResourceOption.builder(
                            "default_headers", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("HTTP headers sent with every Anthropic request.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> DEFAULT_QUERY =
            ResourceOption.builder(
                            "default_query", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("URL query parameters sent with every Anthropic request.")
                    .build();

    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .description(
                            "Request timeout. Unitless integers are milliseconds. Zero disables timeouts. Omit for the SDK default.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .constraint(NumericRange.atLeast(0))
                    .description(
                            "Maximum SDK retries after the first attempt. Zero disables retries. Omit for the SDK default.")
                    .build();

    private AnthropicConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
        validateHeaders(DEFAULT_HEADERS.getKey(), get(DEFAULT_HEADERS));
        validateQuery(DEFAULT_QUERY.getKey(), get(DEFAULT_QUERY));
        validateTimeout(get(TIMEOUT));
    }

    static void validateQuery(String key, Map<?, ?> query) {
        if (query != null) {
            query.forEach(
                    (name, value) -> {
                        if (!(name instanceof String) || !(value instanceof String)) {
                            throw new IllegalArgumentException(
                                    key + ": expected string names and values");
                        }
                    });
        }
    }

    static void validateTimeout(Duration timeout) {
        if (timeout != null
                && (timeout.isNegative()
                        || timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0)) {
            throw new IllegalArgumentException(
                    "timeout must be between Duration.ZERO and Duration.ofMillis(Integer.MAX_VALUE).");
        }
    }

    static void validateHeaders(String key, Map<?, ?> headers) {
        if (headers == null) {
            return;
        }
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<?, ?> entry : headers.entrySet()) {
            Object name = entry.getKey();
            if (!(name instanceof String) || !HEADER_NAME.matcher((String) name).matches()) {
                throw new IllegalArgumentException(key + ": invalid HTTP header name");
            }
            if (!names.add((String) name)) {
                throw new IllegalArgumentException(key + ": duplicate HTTP header name");
            }
            Object value = entry.getValue();
            if (!(value instanceof String)
                    || ((String) value).contains("\r")
                    || ((String) value).contains("\n")) {
                throw new IllegalArgumentException(
                        key + ": expected string values without line breaks");
            }
        }
    }

    static AnthropicConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        return new AnthropicConnectionConfiguration(arguments == null ? Map.of() : arguments);
    }
}
