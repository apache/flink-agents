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

package org.apache.flink.agents.integrations.chatmodels.ollama;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Initialization parameters for {@link OllamaChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class OllamaSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.OLLAMA_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .required()
                    .description("Name of the Ollama model to use.")
                    .build();

    public static final ResourceOption<Double> TEMPERATURE =
            ResourceOption.builder("temperature", Double.class)
                    .constraint(NumericRange.atLeast(0.0))
                    .description("The temperature to use for sampling.")
                    .build();

    public static final ResourceOption<Integer> NUM_CTX =
            ResourceOption.builder("num_ctx", Integer.class)
                    .constraint(NumericRange.greaterThan(0))
                    .description("The maximum number of context tokens for the model.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description("Additional Ollama parameters overriding named setup parameters.")
                    .build();

    public static final ResourceOption<Object> KEEP_ALIVE =
            ResourceOption.builder("keep_alive", Object.class)
                    .description(
                            "Duration string or seconds to keep the model loaded; null uses the server default.")
                    .build();

    public static final ResourceOption<Object> THINK =
            ResourceOption.builder("think", Object.class)
                    .description("Thinking mode: true, false, low, medium, or high.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Boolean> EXTRACT_REASONING =
            ResourceOption.builder("extract_reasoning", Boolean.class)
                    .defaultValue(true)
                    .description("Extract reasoning from the response into reasoning blocks.")
                    .build();

    private static final List<ResourceOption<?>> MODEL_OPTIONS =
            List.of(MODEL, TEMPERATURE, NUM_CTX, KEEP_ALIVE, THINK, EXTRACT_REASONING);

    private OllamaSetupConfiguration(Map<String, Object> arguments) {
        super(validateModelType(mergeModelParameters(arguments)));
        if (get(MODEL).isBlank()) {
            throw new IllegalArgumentException("Chat model setup model must not be blank.");
        }
        Object think = get(THINK);
        if (think != null
                && !(think instanceof Boolean)
                && !List.of("low", "medium", "high").contains(think)) {
            throw new IllegalArgumentException("think: expected a boolean or low, medium, high");
        }
        Object keepAlive = get(KEEP_ALIVE);
        if (keepAlive != null
                && !(keepAlive instanceof String)
                && (!(keepAlive instanceof Number)
                        || !Double.isFinite(((Number) keepAlive).doubleValue()))) {
            throw new IllegalArgumentException(
                    "keep_alive: expected a duration string or number of seconds");
        }
        for (Object key : get(ADDITIONAL_KWARGS).keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException("additional_kwargs: expected string keys");
            }
        }
    }

    private static Map<String, Object> validateModelType(Map<String, Object> arguments) {
        Object model = arguments.get(MODEL.getKey());
        if (model != null && !(model instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        return arguments;
    }

    private static Map<String, Object> mergeModelParameters(Map<String, Object> arguments) {
        Object raw = arguments.get(ADDITIONAL_KWARGS.getKey());
        if (!(raw instanceof Map)) {
            return arguments;
        }
        Map<?, ?> extras = new HashMap<>((Map<?, ?>) raw);
        Map<String, Object> merged = new HashMap<>(arguments);
        for (ResourceOption<?> option : MODEL_OPTIONS) {
            String key = option.getKey();
            if (extras.containsKey(key)) {
                merged.put(key, extras.remove(key));
            }
        }
        merged.put(ADDITIONAL_KWARGS.getKey(), extras);
        return merged;
    }

    Map<String, Object> modelParameters() {
        Map<String, Object> parameters = new HashMap<>(get(ADDITIONAL_KWARGS));
        for (ResourceOption<?> option : MODEL_OPTIONS) {
            Object value = get(option);
            if (value != null) {
                parameters.put(option.getKey(), value);
            } else {
                parameters.remove(option.getKey());
            }
        }
        return parameters;
    }

    public static OllamaSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new OllamaSetupConfiguration(arguments);
    }
}
