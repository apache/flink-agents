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
package org.apache.flink.agents.integrations.chatmodels.watsonx;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.utils.StringValidationUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Initialization parameters for {@link WatsonxChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class WatsonxSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.WATSONX_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue(WatsonxChatModelSetup.DEFAULT_MODEL)
                    .description("watsonx.ai model ID. Omit or set to null to use the default.")
                    .build();

    public static final ResourceOption<Double> TEMPERATURE =
            ResourceOption.builder("temperature", Double.class)
                    .defaultValue(WatsonxChatModelSetup.DEFAULT_TEMPERATURE)
                    .constraint(NumericRange.closed(0.0, 2.0))
                    .description("Sampling temperature between 0 and 2 inclusive.")
                    .build();

    public static final ResourceOption<Integer> MAX_TOKENS =
            ResourceOption.builder("max_tokens", Integer.class)
                    .constraint(NumericRange.closed(1, Integer.MAX_VALUE))
                    .description(
                            "Maximum number of tokens to generate. Omit to use the provider default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Boolean> EXTRACT_REASONING =
            ResourceOption.builder("extract_reasoning", Boolean.class)
                    .defaultValue(false)
                    .description("Extract reasoning blocks from the response text.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description("Additional watsonx.ai chat parameters such as top_p and seed.")
                    .build();

    private static final Set<String> RESERVED_ADDITIONAL_KWARGS =
            Set.of(
                    "model",
                    "model_id",
                    "messages",
                    "tools",
                    "project_id",
                    "space_id",
                    "temperature",
                    "max_tokens",
                    "extract_reasoning",
                    "tool_choice",
                    "tool_choice_option");

    private WatsonxSetupConfiguration(Map<String, Object> arguments) {
        super(arguments);
        if (get(MODEL).isBlank()) {
            throw new IllegalArgumentException("Chat model setup model must not be blank.");
        }
        validateAdditionalKwargs(get(ADDITIONAL_KWARGS));
    }

    static WatsonxSetupConfiguration fromArguments(Map<String, Object> arguments) {
        Object model = arguments.get(MODEL.getKey());
        if (model != null && !(model instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        if (model == null && arguments.containsKey(MODEL.getKey())) {
            arguments = new HashMap<>(arguments);
            arguments.remove(MODEL.getKey());
        }
        return new WatsonxSetupConfiguration(arguments);
    }

    static void validateAdditionalKwargs(Map<?, ?> kwargs) {
        for (Object key : kwargs.keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException("additional_kwargs: expected string keys");
            }
            if (RESERVED_ADDITIONAL_KWARGS.contains(key)) {
                throw new IllegalArgumentException(
                        "additional_kwargs must not contain reserved typed field: " + key);
            }
        }
    }

    // Direct calls and overrides bypass setup construction. Only parse supplied options.
    static Map<String, Object> requestParameters(Map<String, Object> arguments) {
        StringValidationUtils.requireNonBlank(
                arguments == null ? null : arguments.get(MODEL.getKey()), MODEL.getKey());
        Map<String, Object> params = new HashMap<>(arguments);
        for (ResourceOption<?> option :
                List.of(TEMPERATURE, MAX_TOKENS, EXTRACT_REASONING, ADDITIONAL_KWARGS)) {
            String key = option.getKey();
            if (params.containsKey(key)) {
                params.put(key, parse(option, params.get(key)));
            }
        }
        return params;
    }
}
