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
package org.apache.flink.agenticstreams.integrations.chatmodels.openai;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;

import java.time.Duration;
import java.util.ArrayList;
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

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> EXTRA_HEADERS =
            ResourceOption.builder(
                            "extra_headers", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("HTTP headers that override connection defaults.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> EXTRA_QUERY =
            ResourceOption.builder("extra_query", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("URL query parameters that override matching connection defaults.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .description("Override the connection timeout. Zero disables timeouts.")
                    .build();

    static final Set<String> REASONING_EFFORTS =
            Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");

    private final ResourceOption<String> modelOption;

    static List<ResourceOption<?>> modelOptions(ResourceOption<?>... providerOptions) {
        List<ResourceOption<?>> options =
                new ArrayList<>(
                        List.of(
                                TEMPERATURE,
                                PARALLEL_TOOL_CALLS,
                                STRICT,
                                EXTRA_HEADERS,
                                EXTRA_QUERY,
                                TIMEOUT));
        options.addAll(List.of(providerOptions));
        return List.copyOf(options);
    }

    OpenAICompatibleSetupConfiguration(
            Map<String, Object> arguments,
            ResourceOption<String> modelOption,
            List<ResourceOption<?>> modelOptions) {
        super(arguments, modelOptions);
        this.modelOption = modelOption;
        validateRequestOptions(get(EXTRA_HEADERS), get(EXTRA_QUERY), get(TIMEOUT));
    }

    @Override
    @Experimental(since = ApiVersions.V1_0_0)
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        Map<String, Object> overrides = super.parseParameters(arguments);
        validateRequestOptions(
                (Map<?, ?>) overrides.get(EXTRA_HEADERS.getKey()),
                (Map<?, ?>) overrides.get(EXTRA_QUERY.getKey()),
                (Duration) overrides.get(TIMEOUT.getKey()));
        return overrides;
    }

    private static void validateRequestOptions(
            Map<?, ?> headers, Map<?, ?> query, Duration timeout) {
        OpenAICompatibleConnectionConfiguration.validateStringMap(EXTRA_HEADERS.getKey(), headers);
        OpenAICompatibleConnectionConfiguration.validateStringMap(EXTRA_QUERY.getKey(), query);
        if (timeout != null) {
            OpenAIChatCompletionsUtils.validateTimeout(timeout);
        }
    }

    String model() {
        return get(modelOption);
    }
}
