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
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.utils.StringValidationUtils;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Initialization parameters for {@link AzureOpenAIChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class AzureOpenAIConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.AZURE_OPENAI_CONNECTION;

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .required()
                    .description("Azure OpenAI API key.")
                    .build();

    public static final ResourceOption<String> API_VERSION =
            ResourceOption.builder("api_version", String.class)
                    .required()
                    .description("Azure OpenAI REST API version.")
                    .build();

    public static final ResourceOption<String> AZURE_ENDPOINT =
            ResourceOption.builder("azure_endpoint", String.class)
                    .required()
                    .description("Azure OpenAI resource or gateway URL.")
                    .build();

    public static final ResourceOption<String> AZURE_URL_PATH_MODE =
            ResourceOption.builder("azure_url_path_mode", String.class)
                    .defaultValue("AUTO")
                    .constraint(new AllowedValues<>(Set.of("AUTO", "LEGACY", "UNIFIED")))
                    .description("Azure URL path mode. Use LEGACY for a deployment-scoped gateway.")
                    .build();

    public static final ResourceOption<Duration> TIMEOUT =
            OpenAICompatibleConnectionConfiguration.TIMEOUT;

    public static final ResourceOption<Integer> MAX_RETRIES =
            OpenAICompatibleConnectionConfiguration.MAX_RETRIES;

    private final Duration timeout;

    AzureOpenAIConnectionConfiguration(Map<String, Object> arguments) {
        super(connectionArguments(arguments));
        this.timeout = OpenAIChatCompletionsUtils.normalizeTimeout(get(TIMEOUT));
    }

    Duration timeout() {
        return timeout;
    }

    private static Map<String, Object> connectionArguments(Map<String, Object> arguments) {
        Map<String, Object> options = arguments == null ? Map.of() : arguments;
        // ResourceConfiguration can convert arbitrary objects to strings. Check the original
        // values so numbers and containers cannot become credentials or endpoints.
        for (ResourceOption<String> option : List.of(API_KEY, API_VERSION, AZURE_ENDPOINT)) {
            StringValidationUtils.requireNonBlank(options.get(option.getKey()), option.getKey());
        }
        String key = AZURE_URL_PATH_MODE.getKey();
        if (!options.containsKey(key)) {
            return options;
        }
        String mode = StringValidationUtils.requireNonBlank(options.get(key), key);
        Map<String, Object> normalized = new HashMap<>(options);
        normalized.put(key, mode.trim().toUpperCase(Locale.ROOT));
        return normalized;
    }
}
