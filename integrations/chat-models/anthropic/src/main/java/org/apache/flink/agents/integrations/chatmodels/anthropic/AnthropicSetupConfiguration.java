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
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.HashMap;
import java.util.Map;

/** Initialization parameters for {@link AnthropicChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class AnthropicSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.ANTHROPIC_SETUP;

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

    public static final ResourceOption<Double> TEMPERATURE =
            ResourceOption.builder("temperature", Double.class)
                    .defaultValue(0.1d)
                    .constraint(NumericRange.closed(0.0, 1.0))
                    .description("Sampling temperature for models that support it.")
                    .build();

    public static final ResourceOption<Boolean> JSON_PREFILL =
            ResourceOption.builder("json_prefill", Boolean.class)
                    .defaultValue(false)
                    .description(
                            "Prefill a JSON object on supported models without tools or output_config.")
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

    static void validateAdditionalKwargs(Map<?, ?> kwargs) {
        for (Object key : kwargs.keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException("additional_kwargs: expected string keys");
            }
            // Raw SDK body properties override typed fields, including the model used for
            // capability checks.
            if (MODEL.getKey().equals(key) || MAX_TOKENS.getKey().equals(key)) {
                throw new IllegalArgumentException(
                        "Set " + key + " at the top level, outside additional_kwargs.");
            }
        }
        Object temperature = kwargs.get(TEMPERATURE.getKey());
        if (temperature instanceof Number) {
            try {
                TEMPERATURE.validate(((Number) temperature).doubleValue());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("additional_kwargs." + e.getMessage(), e);
            }
        }
    }
}
