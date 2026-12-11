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
import org.apache.flink.agents.api.utils.StringValidationUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Initialization parameters for {@link OllamaChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class OllamaSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.OLLAMA_SETUP;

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

    private OllamaSetupConfiguration(Map<String, Object> arguments) {
        super(arguments);
        StringValidationUtils.requireNonBlank(get(MODEL), MODEL.getKey());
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
        if (!get(ADDITIONAL_KWARGS).isEmpty()) {
            modelParameters();
        }
    }

    Map<String, Object> modelParameters() {
        List<ResourceOption<?>> options =
                List.of(MODEL, TEMPERATURE, NUM_CTX, KEEP_ALIVE, THINK, EXTRACT_REASONING);
        Map<String, Object> parameters = new HashMap<>();
        for (ResourceOption<?> option : options) {
            parameters.put(option.getKey(), get(option));
        }
        parameters.putAll(get(ADDITIONAL_KWARGS));
        if (!get(ADDITIONAL_KWARGS).isEmpty()) {
            Map<String, Object> arguments = new HashMap<>();
            arguments.put(CONNECTION.getKey(), get(CONNECTION));
            for (ResourceOption<?> option : options) {
                arguments.put(option.getKey(), parameters.get(option.getKey()));
            }
            OllamaSetupConfiguration effective = fromArguments(arguments);
            for (ResourceOption<?> option : options) {
                parameters.put(option.getKey(), effective.get(option));
            }
        }
        for (ResourceOption<?> option : options) {
            if (parameters.get(option.getKey()) == null) {
                parameters.remove(option.getKey());
            }
        }
        return parameters;
    }

    public static OllamaSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new OllamaSetupConfiguration(arguments);
    }
}
