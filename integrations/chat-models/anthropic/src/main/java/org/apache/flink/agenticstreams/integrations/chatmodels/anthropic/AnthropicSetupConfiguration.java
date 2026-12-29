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
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Initialization parameters for {@link AnthropicChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class AnthropicSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.ANTHROPIC_SETUP;

    private static final Set<String> EFFORT_LEVELS =
            Set.of("low", "medium", "high", "xhigh", "max");
    private static final Set<String> RESERVED_BODY_KEYS = Set.of("json_prefill", "system");

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue("claude-sonnet-4-6")
                    .constraint(new NonBlank())
                    .description(
                            "Anthropic model name. Omit or set to null to use the setup default.")
                    .build();

    public static final ResourceOption<Long> MAX_TOKENS =
            ResourceOption.builder("max_tokens", Long.class)
                    .defaultValue(1024L)
                    .constraint(NumericRange.atLeast(1L))
                    .description("Maximum number of output tokens.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<String> EFFORT =
            ResourceOption.builder("effort", String.class)
                    .constraint(new AllowedValues<>(EFFORT_LEVELS))
                    .description(
                            "Reasoning effort sent as output_config.effort on supported models.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<List<String>> STOP_SEQUENCES =
            ResourceOption.builder("stop_sequences", (Class<List<String>>) (Class<?>) List.class)
                    .description("Stop generation when the model emits one of these strings.")
                    .build();

    public static final ResourceOption<Boolean> STRICT_TOOLS =
            ResourceOption.builder("strict_tools", Boolean.class)
                    .defaultValue(false)
                    .description("Enforce the declared input schemas for tool calls.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> EXTRA_HEADERS =
            ResourceOption.builder(
                            "extra_headers", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("HTTP headers overriding matching connection defaults.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> EXTRA_QUERY =
            ResourceOption.builder("extra_query", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("URL query parameters overriding matching connection defaults.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .description(
                            "Request timeout overriding the connection timeout. Zero disables timeouts.")
                    .build();

    private AnthropicSetupConfiguration(Map<String, Object> arguments) {
        super(
                arguments,
                List.of(
                        MODEL,
                        MAX_TOKENS,
                        EFFORT,
                        STOP_SEQUENCES,
                        STRICT_TOOLS,
                        EXTRA_HEADERS,
                        EXTRA_QUERY,
                        TIMEOUT));
        AnthropicConnectionConfiguration.validateHeaders(
                EXTRA_HEADERS.getKey(), get(EXTRA_HEADERS));
        AnthropicConnectionConfiguration.validateQuery(EXTRA_QUERY.getKey(), get(EXTRA_QUERY));
        AnthropicConnectionConfiguration.validateTimeout(get(TIMEOUT));
        validateStopSequences(get(STOP_SEQUENCES));
        validateBody(get(ADDITIONAL_KWARGS));
    }

    @Override
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        Map<String, Object> overrides = super.parseParameters(arguments);
        AnthropicConnectionConfiguration.validateHeaders(
                EXTRA_HEADERS.getKey(), (Map<?, ?>) overrides.get(EXTRA_HEADERS.getKey()));
        AnthropicConnectionConfiguration.validateQuery(
                EXTRA_QUERY.getKey(), (Map<?, ?>) overrides.get(EXTRA_QUERY.getKey()));
        AnthropicConnectionConfiguration.validateTimeout(
                (Duration) overrides.get(TIMEOUT.getKey()));
        validateStopSequences(overrides.get(STOP_SEQUENCES.getKey()));
        validateBody(overrides);
        return overrides;
    }

    static AnthropicSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new AnthropicSetupConfiguration(arguments);
    }

    private static void validateStopSequences(Object stops) {
        if (stops != null
                && (!(stops instanceof List)
                        || ((List<?>) stops)
                                .stream().anyMatch(value -> !(value instanceof String)))) {
            throw new IllegalArgumentException("stop_sequences: expected a list of strings");
        }
    }

    private static void validateBody(Map<String, Object> parameters) {
        for (String key : RESERVED_BODY_KEYS) {
            if (parameters.containsKey(key)) {
                throw new IllegalArgumentException("Unsupported Anthropic parameter: " + key);
            }
        }
        if (!parameters.containsKey("output_config")) {
            return;
        }
        Object config = parameters.get("output_config");
        if (!(config instanceof Map)
                || ((Map<?, ?>) config)
                        .keySet().stream().anyMatch(key -> !(key instanceof String))) {
            throw new IllegalArgumentException("output_config: expected a map with string keys");
        }
    }
}
