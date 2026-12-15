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

package org.apache.flink.agents.integrations.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.RetryExecutor;
import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.DurationUtils;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.integrations.mcp.auth.ApiKeyAuth;
import org.apache.flink.agents.integrations.mcp.auth.Auth;
import org.apache.flink.agents.integrations.mcp.auth.BearerTokenAuth;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Initialization parameters for {@link MCPServer}. */
@Stable(since = ApiVersions.V1_0_0)
public final class MCPServerConfiguration extends ResourceConfiguration {
    // The annotation selects the implementation when building the plan.
    public static final String RESOURCE_NAME = ResourceName.MCP_SERVER;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final RetryExecutor DEFAULT_RETRY = RetryExecutor.withDefaults();

    // RetryExecutor counts attempts in an int, so the last of max_retries + 1 attempts must fit.
    private static final int MAX_RETRIES_LIMIT = Integer.MAX_VALUE - 1;

    // Python's timedelta ends just below this. RetryExecutor adds one to the window and doubles
    // it in a long, which cannot overflow below this limit.
    private static final Duration BACKOFF_LIMIT = Duration.ofDays(1_000_000_000L);

    public static final ResourceOption<String> ENDPOINT =
            ResourceOption.builder("endpoint", String.class)
                    .required()
                    .description("Full HTTP or HTTPS URL of the MCP server, including its path.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> HEADERS =
            ResourceOption.builder("headers", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("Custom HTTP headers with string names and values.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Auth> AUTH =
            ResourceOption.builder("auth", Auth.class)
                    .description(
                            "Authentication configuration. Built-in auth replaces conflicting headers.")
                    .build();

    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .defaultValue(Duration.ofSeconds(30))
                    .description(
                            "Positive HTTP and MCP request timeout. Integers are milliseconds.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .defaultValue(DEFAULT_RETRY.getMaxRetries())
                    .constraint(NumericRange.closed(0, MAX_RETRIES_LIMIT))
                    .description(
                            "Maximum retries after a transient failure. Zero disables retries.")
                    .build();

    public static final ResourceOption<Duration> INITIAL_BACKOFF =
            ResourceOption.builder("initial_backoff", Duration.class)
                    .defaultValue(Duration.ofMillis(DEFAULT_RETRY.getInitialBackoffMs()))
                    .description("Initial retry window in non-negative whole milliseconds.")
                    .build();

    public static final ResourceOption<Duration> MAX_BACKOFF =
            ResourceOption.builder("max_backoff", Duration.class)
                    .defaultValue(Duration.ofMillis(DEFAULT_RETRY.getMaxBackoffMs()))
                    .description(
                            "Maximum retry window in whole milliseconds, at least initial_backoff.")
                    .build();

    MCPServerConfiguration(Map<String, Object> arguments) {
        super(normalize(arguments));
        validateEndpoint(get(ENDPOINT));
        if (!DurationUtils.isPositive(get(TIMEOUT))) {
            throw new IllegalArgumentException("timeout must be a positive duration.");
        }
        validateBackoff(INITIAL_BACKOFF);
        validateBackoff(MAX_BACKOFF);
        if (get(MAX_BACKOFF).compareTo(get(INITIAL_BACKOFF)) < 0) {
            throw new IllegalArgumentException("max_backoff must be >= initial_backoff.");
        }
        Auth auth = get(AUTH);
        if (auth instanceof BearerTokenAuth) {
            checkHeaderText(AUTH, ((BearerTokenAuth) auth).getToken());
        } else if (auth instanceof ApiKeyAuth) {
            checkHeaderText(AUTH, ((ApiKeyAuth) auth).getHeaderName());
            checkHeaderText(AUTH, ((ApiKeyAuth) auth).getApiKey());
        }
    }

    // The HTTP clients reject these characters on first use and echo the header value.
    private static void checkHeaderText(ResourceOption<?> option, String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < ' ' && c != '\t') || c == '\u007f') {
                throw new IllegalArgumentException(
                        option.getKey()
                                + ": HTTP header names and values must not contain control"
                                + " characters.");
            }
        }
    }

    private static Map<String, Object> normalize(Map<String, Object> arguments) {
        if (arguments == null) {
            return Map.of();
        }
        Map<String, Object> values = new HashMap<>(arguments);
        rename(values, "maxRetries", MAX_RETRIES);
        rename(values, "initialBackoff", INITIAL_BACKOFF);
        rename(values, "maxBackoff", MAX_BACKOFF);
        Object endpoint = values.get(ENDPOINT.getKey());
        if (endpoint != null && !(endpoint instanceof String)) {
            throw new IllegalArgumentException("endpoint: expected a string.");
        }
        Object headers = values.get(HEADERS.getKey());
        if (headers instanceof Map) {
            Map<?, ?> copy = new HashMap<>((Map<?, ?>) headers);
            copy.forEach(
                    (key, value) -> {
                        if (!(key instanceof String) || !(value instanceof String)) {
                            throw new IllegalArgumentException(
                                    "headers: expected string names and values.");
                        }
                        checkHeaderText(HEADERS, (String) key);
                        checkHeaderText(HEADERS, (String) value);
                    });
            values.put(HEADERS.getKey(), copy);
        }
        // A plan JSON round trip turns the descriptor's Auth into a tagged map.
        Object auth = values.get(AUTH.getKey());
        if (auth instanceof Map) {
            try {
                values.put(AUTH.getKey(), MAPPER.convertValue(auth, Auth.class));
            } catch (IllegalArgumentException ignored) {
                // Jackson's error may include credentials.
                throw new IllegalArgumentException(
                        "auth: expected an Auth or a map whose authType is basic, bearer or"
                                + " api_key.");
            }
        }
        return values;
    }

    private static void rename(Map<String, Object> values, String alias, ResourceOption<?> option) {
        String key = option.getKey();
        if (values.containsKey(alias)) {
            if (values.containsKey(key)) {
                throw new IllegalArgumentException(
                        "Specify only one of " + key + " and " + alias + ".");
            }
            values.put(key, values.remove(alias));
        }
    }

    private static void validateEndpoint(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            if (("http".equalsIgnoreCase(uri.getScheme())
                            || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getPort() <= 65535) {
                return;
            }
        } catch (IllegalArgumentException ignored) {
            // A malformed URL may contain credentials.
        }
        throw new IllegalArgumentException("endpoint: expected an HTTP or HTTPS URL with a host.");
    }

    private void validateBackoff(ResourceOption<Duration> option) {
        Duration value = get(option);
        if (value.isNegative()
                || value.getNano() % 1_000_000 != 0
                || value.compareTo(BACKOFF_LIMIT) >= 0) {
            throw new IllegalArgumentException(
                    option.getKey()
                            + " must be a non-negative whole number of milliseconds below"
                            + " 1000000000 days.");
        }
    }
}
