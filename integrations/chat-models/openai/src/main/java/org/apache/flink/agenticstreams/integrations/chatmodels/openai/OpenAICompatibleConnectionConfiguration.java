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

import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;

import java.time.Duration;
import java.util.Map;

/** Transport options shared by OpenAI and compatible chat model providers. */
@Stable(since = ApiVersions.V1_0_0)
public abstract class OpenAICompatibleConnectionConfiguration extends ResourceConfiguration {
    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .defaultValue(
                            Duration.ofSeconds(OpenAIChatCompletionsUtils.DEFAULT_TIMEOUT_SECONDS))
                    .description("Request timeout up to 2147483647 ms. Zero disables timeouts.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .defaultValue(OpenAIChatCompletionsUtils.DEFAULT_MAX_RETRIES)
                    .constraint(NumericRange.atLeast(0))
                    .description(
                            "Maximum SDK retries after the first attempt. Zero disables retries.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> DEFAULT_HEADERS =
            ResourceOption.builder(
                            "default_headers", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("Extra HTTP headers included in every request.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, String>> DEFAULT_QUERY =
            ResourceOption.builder(
                            "default_query", (Class<Map<String, String>>) (Class<?>) Map.class)
                    .description("URL query parameters for every request.")
                    .build();

    private final String apiKey;
    private final String apiBaseUrl;
    private final Duration timeout;

    OpenAICompatibleConnectionConfiguration(
            Map<String, Object> arguments,
            ResourceOption<String> apiKeyOption,
            ResourceOption<String> baseUrlOption) {
        super(arguments == null ? Map.of() : arguments);
        this.timeout = OpenAIChatCompletionsUtils.normalizeTimeout(get(TIMEOUT));
        this.apiKey = get(apiKeyOption);
        this.apiBaseUrl = get(baseUrlOption);
        validateStringMap(DEFAULT_HEADERS.getKey(), get(DEFAULT_HEADERS));
        validateStringMap(DEFAULT_QUERY.getKey(), get(DEFAULT_QUERY));
    }

    static void validateStringMap(String key, Map<?, ?> values) {
        if (values != null) {
            values.forEach(
                    (name, value) -> {
                        if (!(name instanceof String) || !(value instanceof String)) {
                            throw new IllegalArgumentException(
                                    key + ": expected string names and values");
                        }
                    });
        }
    }

    Duration timeout() {
        return timeout;
    }

    OpenAIClient createClient() {
        OpenAIOkHttpClient.Builder builder =
                new OpenAIOkHttpClient.Builder()
                        .apiKey(apiKey)
                        .timeout(OpenAIChatCompletionsUtils.toSdkTimeout(timeout()))
                        .maxRetries(get(MAX_RETRIES));
        if (apiBaseUrl != null) {
            builder.baseUrl(apiBaseUrl);
        }
        if (get(DEFAULT_HEADERS) != null) {
            get(DEFAULT_HEADERS).forEach(builder::putHeader);
        }
        if (get(DEFAULT_QUERY) != null) {
            get(DEFAULT_QUERY).forEach(builder::putQueryParam);
        }
        return builder.build();
    }
}
