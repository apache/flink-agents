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

package org.apache.flink.agenticstreams.integrations.chatmodels.gemini;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/** Initialization parameters for {@link GeminiChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class GeminiConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.GEMINI_CONNECTION;

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .constraint(new NonBlank())
                    .description(
                            "Developer API key. Omit for Vertex AI or a proxy that injects the key.")
                    .build();

    public static final ResourceOption<String> BASE_URL =
            ResourceOption.builder("base_url", String.class)
                    .constraint(new NonBlank())
                    .description("Custom Gemini endpoint. Omit to use the SDK endpoint.")
                    .build();

    public static final ResourceOption<Integer> TIMEOUT =
            ResourceOption.builder("timeout", Integer.class)
                    .constraint(NumericRange.atLeast(0))
                    .description(
                            "Request timeout in milliseconds. Zero disables it. Omit for the SDK default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .constraint(NumericRange.closedOpen(0, Integer.MAX_VALUE))
                    .description(
                            "Maximum SDK retries after the first attempt. Zero disables retries. Omit for the SDK default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Boolean> VERTEX_AI =
            ResourceOption.builder("vertex_ai", Boolean.class)
                    .defaultValue(false)
                    .description("Use Vertex AI instead of the Gemini Developer API.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<String> PROJECT =
            ResourceOption.builder("project", String.class)
                    .constraint(new NonBlank())
                    .description("Vertex AI project ID. Required with a custom base_url.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<String> LOCATION =
            ResourceOption.builder("location", String.class)
                    .constraint(new NonBlank())
                    .description("Vertex AI location. Required with a custom base_url.")
                    .build();

    private GeminiConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
        if (get(VERTEX_AI)) {
            if (get(API_KEY) != null) {
                throw new IllegalArgumentException(
                        "api_key is only supported for the Gemini Developer API.");
            }
            // With a custom endpoint the SDK discards both values unless both are explicit.
            if (get(BASE_URL) != null && (get(PROJECT) == null || get(LOCATION) == null)) {
                throw new IllegalArgumentException(
                        "Set both project and location explicitly when vertex_ai=true and base_url is set.");
            }
        } else {
            if (get(PROJECT) != null || get(LOCATION) != null) {
                throw new IllegalArgumentException("project and location require vertex_ai=true.");
            }
            if (get(API_KEY) == null && get(BASE_URL) == null) {
                throw new IllegalArgumentException(
                        "Either api_key or base_url must be provided for the Gemini connection.");
            }
        }
    }

    static GeminiConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        if (arguments == null) {
            arguments = Map.of();
        }
        if (arguments.containsKey("model")) {
            throw new IllegalArgumentException(
                    "Set model on GeminiChatModelSetup or pass it to chat().");
        }

        // Timeouts accept integral numbers (including JSON 1500.0), but never numeric strings.
        Object timeout = arguments.get(TIMEOUT.getKey());
        if (timeout != null) {
            arguments = new HashMap<>(arguments);
            arguments.put(TIMEOUT.getKey(), timeoutMillis(timeout));
        }
        return new GeminiConnectionConfiguration(arguments);
    }

    private static int timeoutMillis(Object value) {
        if (value instanceof Number) {
            try {
                return new BigDecimal(value.toString()).intValueExact();
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Report invalid numbers and types with the option name below.
            }
        }
        throw new IllegalArgumentException(
                "timeout: expected an integer between 0 and "
                        + Integer.MAX_VALUE
                        + " milliseconds");
    }
}
