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
package org.apache.flink.agents.integrations.chatmodels.anthropic;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Initialization parameters for {@link AnthropicChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class AnthropicSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.ANTHROPIC_SETUP;

    private static final Set<String> EFFORT_LEVELS =
            Set.of("low", "medium", "high", "xhigh", "max");
    private static final Set<String> RESERVED_BODY_KEYS =
            Set.of(
                    "model",
                    "max_tokens",
                    "strict_tools",
                    "json_prefill",
                    "messages",
                    "system",
                    "tools");

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue("claude-sonnet-4-6")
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

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "Additional Messages API parameters. Set model and max_tokens at the top level.")
                    .build();

    private AnthropicSetupConfiguration(Map<String, Object> arguments) {
        super(arguments);
        if (get(MODEL).isBlank()) {
            throw new IllegalArgumentException("Chat model setup model must not be blank.");
        }
        if (get(STOP_SEQUENCES) != null) {
            validateStopSequences(get(STOP_SEQUENCES), STOP_SEQUENCES.getKey());
        }
        validateAdditionalKwargs(get(ADDITIONAL_KWARGS));
    }

    static AnthropicSetupConfiguration fromArguments(Map<String, Object> arguments) {
        Object model = arguments.get(MODEL.getKey());
        if (model != null && !(model instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        if (model == null && arguments.containsKey(MODEL.getKey())) {
            arguments = new HashMap<>(arguments);
            arguments.remove(MODEL.getKey());
        }
        return new AnthropicSetupConfiguration(arguments);
    }

    static void validateStopSequences(Object stops, String key) {
        if (!(stops instanceof List)
                || ((List<?>) stops).stream().anyMatch(value -> !(value instanceof String))) {
            throw new IllegalArgumentException(key + ": expected a list of strings");
        }
    }

    static void validateAdditionalKwargs(Map<?, ?> kwargs) {
        for (Object key : kwargs.keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException("additional_kwargs: expected string keys");
            }
            if (RESERVED_BODY_KEYS.contains(key)) {
                throw new IllegalArgumentException("Unsupported additional_kwargs key: " + key);
            }
        }
        if (kwargs.containsKey(EFFORT.getKey())) {
            Object effort = kwargs.get(EFFORT.getKey());
            if (!(effort instanceof String) || !EFFORT_LEVELS.contains(effort)) {
                throw new IllegalArgumentException(
                        "additional_kwargs.effort: expected a supported effort level");
            }
        }
        if (kwargs.containsKey(STOP_SEQUENCES.getKey())) {
            validateStopSequences(
                    kwargs.get(STOP_SEQUENCES.getKey()), "additional_kwargs.stop_sequences");
        }
        outputConfig(kwargs);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> outputConfig(Map<?, ?> kwargs) {
        if (!kwargs.containsKey("output_config")) {
            return Map.of();
        }
        Object config = kwargs.get("output_config");
        if (!(config instanceof Map)
                || ((Map<?, ?>) config)
                        .keySet().stream().anyMatch(key -> !(key instanceof String))) {
            throw new IllegalArgumentException(
                    "additional_kwargs.output_config: expected a map with string keys");
        }
        return (Map<String, Object>) config;
    }
}
