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

import javax.annotation.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
                    .constraint(NumericRange.closed(0.0, 2.0))
                    .description(
                            "Sampling temperature between 0 and 2 inclusive. Omit to use the model default.")
                    .build();

    public static final ResourceOption<Integer> MAX_COMPLETION_TOKENS =
            ResourceOption.builder("max_completion_tokens", Integer.class)
                    .constraint(NumericRange.closed(0, Integer.MAX_VALUE))
                    .description(
                            "Maximum completion tokens. Zero uses the model's configured maximum.")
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
                    .description(
                            "Additional watsonx.ai parameters overriding named setup parameters.")
                    .build();

    private static final List<ResourceOption<?>> MODEL_OPTIONS =
            List.of(MODEL, TEMPERATURE, MAX_COMPLETION_TOKENS, EXTRACT_REASONING);

    private WatsonxSetupConfiguration(Map<String, Object> arguments) {
        super(arguments);
        if (get(MODEL).isBlank()) {
            throw new IllegalArgumentException("Chat model setup model must not be blank.");
        }
    }

    static WatsonxSetupConfiguration fromArguments(Map<String, Object> arguments) {
        rejectLegacyTokenLimit(arguments);
        Map<String, Object> merged = new HashMap<>(arguments);
        Object raw = merged.get(ADDITIONAL_KWARGS.getKey());
        if (raw instanceof Map) {
            // Pull declared options out of the extras before parsing. Only the effective
            // values should be validated, including when they explicitly clear a setting.
            Map<?, ?> extras = new HashMap<>((Map<?, ?>) raw);
            rejectLegacyTokenLimit(extras);
            for (Object key : extras.keySet()) {
                if (!(key instanceof String)) {
                    throw new IllegalArgumentException("additional_kwargs: expected string keys");
                }
                if (WatsonxChatModelConnection.REQUEST_OWNED_PARAMS.contains(key)) {
                    throw new IllegalArgumentException("additional_kwargs must not contain " + key);
                }
            }
            for (ResourceOption<?> option : MODEL_OPTIONS) {
                String key = option.getKey();
                if (extras.containsKey(key)) {
                    merged.put(key, extras.remove(key));
                }
            }
            merged.put(ADDITIONAL_KWARGS.getKey(), extras);
        }
        Object model = merged.get(MODEL.getKey());
        if (model == null) {
            merged.remove(MODEL.getKey());
        } else if (!(model instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        return new WatsonxSetupConfiguration(merged);
    }

    private static void rejectLegacyTokenLimit(Map<?, ?> parameters) {
        if (parameters.containsKey("max_tokens")) {
            throw new IllegalArgumentException("Use max_completion_tokens instead of max_tokens.");
        }
    }

    /** Parse only declared options supplied for this call, without applying setup defaults. */
    static Map<String, Object> parseOverrides(@Nullable Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return Map.of();
        }
        rejectLegacyTokenLimit(arguments);
        if (arguments.containsKey(ADDITIONAL_KWARGS.getKey())) {
            throw new IllegalArgumentException(
                    "additional_kwargs is only allowed during setup initialization.");
        }
        Map<String, Object> overrides = new HashMap<>(arguments);
        for (ResourceOption<?> option : MODEL_OPTIONS) {
            String key = option.getKey();
            if (overrides.containsKey(key)) {
                Object value = overrides.get(key);
                overrides.put(
                        key,
                        option == MODEL
                                ? StringValidationUtils.requireNonBlank(value, key)
                                : parse(option, value));
            }
        }
        return overrides;
    }

    Map<String, Object> modelParameters() {
        Map<String, Object> params = new HashMap<>(get(ADDITIONAL_KWARGS));
        for (ResourceOption<?> option : MODEL_OPTIONS) {
            Object value = get(option);
            if (value != null) {
                params.put(option.getKey(), value);
            }
        }
        return params;
    }
}
