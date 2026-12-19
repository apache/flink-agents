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
package org.apache.flink.agents.integrations.chatmodels.openai;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.utils.StringValidationUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Request options shared by OpenAI and compatible chat model providers. */
@Stable(since = ApiVersions.V1_0_0)
public abstract class OpenAICompatibleSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final ResourceOption<Double> TEMPERATURE =
            ResourceOption.builder("temperature", Double.class)
                    .constraint(NumericRange.closed(0.0, 2.0))
                    .description("Sampling temperature. Omit to use the model default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Boolean> PARALLEL_TOOL_CALLS =
            ResourceOption.builder("parallel_tool_calls", Boolean.class)
                    .description("Allow the model to request multiple tool calls in one turn.")
                    .build();

    public static final ResourceOption<Boolean> STRICT =
            ResourceOption.builder("strict", Boolean.class)
                    .defaultValue(false)
                    .description("Enable strict schema adherence for function tools.")
                    .build();

    static final Set<String> REASONING_EFFORTS =
            Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description("Additional OpenAI parameters overriding named setup parameters.")
                    .build();

    private final List<ResourceOption<?>> modelOptions;
    private final ResourceOption<String> modelOption;

    static List<ResourceOption<?>> modelOptions(ResourceOption<?>... providerOptions) {
        List<ResourceOption<?>> options =
                new ArrayList<>(List.of(TEMPERATURE, PARALLEL_TOOL_CALLS, STRICT));
        options.addAll(List.of(providerOptions));
        return List.copyOf(options);
    }

    OpenAICompatibleSetupConfiguration(
            Map<String, Object> arguments,
            ResourceOption<String> modelOption,
            List<ResourceOption<?>> modelOptions) {
        super(setupArguments(arguments, modelOption, modelOptions));
        this.modelOptions = modelOptions;
        this.modelOption = modelOption;
        if (model().isBlank()) {
            throw new IllegalArgumentException("Chat model setup model must not be blank.");
        }
    }

    String model() {
        return get(modelOption);
    }

    private static Map<String, Object> setupArguments(
            Map<String, Object> arguments,
            ResourceOption<String> modelOption,
            List<ResourceOption<?>> modelOptions) {
        Map<String, Object> merged = new HashMap<>(arguments);
        Object raw = merged.get(ADDITIONAL_KWARGS.getKey());
        if (raw != null) {
            Map<?, ?> extras = new HashMap<>(ResourceConfiguration.parse(ADDITIONAL_KWARGS, raw));
            requireFlatParameters(extras);
            for (ResourceOption<?> option : modelOptions) {
                String key = option.getKey();
                if (extras.containsKey(key)) {
                    merged.put(key, extras.remove(key));
                }
            }
            for (Object key : extras.keySet()) {
                if (!(key instanceof String)) {
                    throw new IllegalArgumentException("additional_kwargs: expected string keys");
                }
            }
            merged.put(ADDITIONAL_KWARGS.getKey(), extras);
        }
        Object model = merged.get(modelOption.getKey());
        if (model == null) {
            merged.remove(modelOption.getKey());
        } else if (!(model instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        return merged;
    }

    private static void requireFlatParameters(Map<?, ?> parameters) {
        if (parameters.containsKey(ADDITIONAL_KWARGS.getKey())) {
            throw new IllegalArgumentException(
                    "additional_kwargs is only allowed during setup initialization.");
        }
    }

    /** Parse only the overrides supplied for this call, without applying setup defaults. */
    Map<String, Object> parseOverrides(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return new HashMap<>();
        }
        requireFlatParameters(arguments);
        Map<String, Object> overrides = new HashMap<>(arguments);
        for (ResourceOption<?> option : modelOptions) {
            String key = option.getKey();
            if (!arguments.containsKey(key)) {
                continue;
            }
            Object value = arguments.get(key);
            overrides.put(
                    key,
                    option == modelOption
                            ? StringValidationUtils.requireNonBlank(value, key)
                            : ResourceConfiguration.parse(option, value));
        }
        return overrides;
    }

    Map<String, Object> modelParameters() {
        Map<String, Object> parameters = new HashMap<>(get(ADDITIONAL_KWARGS));
        for (ResourceOption<?> option : modelOptions) {
            Object value = get(option);
            if (value != null && (option != STRICT || Boolean.TRUE.equals(value))) {
                parameters.put(option.getKey(), value);
            }
        }
        return parameters;
    }
}
