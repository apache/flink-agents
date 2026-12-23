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
import org.apache.flink.agents.api.configuration.NonBlank;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Initialization parameters for {@link AzureOpenAIChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class AzureOpenAISetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.AZURE_OPENAI_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("Azure deployment name.")
                    .build();

    public static final ResourceOption<String> MODEL_OF_AZURE_DEPLOYMENT =
            ResourceOption.builder("model_of_azure_deployment", String.class)
                    .constraint(new NonBlank())
                    .description(
                            "Backing model name for token metrics and native structured output detection.")
                    .build();

    public static final ResourceOption<Double> TEMPERATURE =
            OpenAICompatibleSetupConfiguration.TEMPERATURE;

    public static final ResourceOption<Integer> MAX_COMPLETION_TOKENS =
            OpenAICompletionsSetupConfiguration.MAX_COMPLETION_TOKENS;

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Map<String, String>> EXTRA_HEADERS =
            AzureOpenAIConnectionConfiguration.stringMapOption(
                    "extra_headers", "HTTP headers that override matching connection defaults.");

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Map<String, String>> EXTRA_QUERY =
            AzureOpenAIConnectionConfiguration.stringMapOption(
                    "extra_query",
                    "URL query parameters that override matching connection defaults.");

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .description("Override the connection timeout. Zero disables timeouts.")
                    .build();

    AzureOpenAISetupConfiguration(Map<String, Object> arguments) {
        super(
                arguments,
                List.of(
                        MODEL,
                        MODEL_OF_AZURE_DEPLOYMENT,
                        TEMPERATURE,
                        MAX_COMPLETION_TOKENS,
                        EXTRA_HEADERS,
                        EXTRA_QUERY,
                        TIMEOUT));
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
        AzureOpenAIConnectionConfiguration.validateHeaders(EXTRA_HEADERS.getKey(), headers);
        AzureOpenAIConnectionConfiguration.validateQuery(EXTRA_QUERY.getKey(), query);
        if (timeout != null) {
            OpenAIChatCompletionsUtils.normalizeTimeout(timeout);
        }
    }
}
