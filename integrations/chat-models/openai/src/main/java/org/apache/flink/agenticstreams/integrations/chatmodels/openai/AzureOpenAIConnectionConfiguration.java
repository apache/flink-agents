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

import com.openai.azure.AzureOpenAIServiceVersion;
import com.openai.azure.AzureUrlPathMode;
import com.openai.azure.credential.AzureApiKeyCredential;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.utils.StringValidationUtils;

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Initialization parameters for {@link AzureOpenAIChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class AzureOpenAIConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.AZURE_OPENAI_CONNECTION;

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("Azure OpenAI API key.")
                    .build();

    public static final ResourceOption<String> API_VERSION =
            ResourceOption.builder("api_version", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("Azure OpenAI REST API version.")
                    .build();

    public static final ResourceOption<String> AZURE_ENDPOINT =
            ResourceOption.builder("azure_endpoint", String.class)
                    .required()
                    .constraint(new NonBlank())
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

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Map<String, String>> DEFAULT_HEADERS =
            OpenAICompatibleConnectionConfiguration.DEFAULT_HEADERS;

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Map<String, String>> DEFAULT_QUERY =
            OpenAICompatibleConnectionConfiguration.DEFAULT_QUERY;

    private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]+");
    private static final Pattern HEADER_VALUE = Pattern.compile("[\\t\\x20-\\x7E]*");

    private final Duration timeout;

    AzureOpenAIConnectionConfiguration(Map<String, Object> arguments) {
        super(connectionArguments(arguments));
        this.timeout = OpenAIChatCompletionsUtils.normalizeTimeout(get(TIMEOUT));
        validateHeaders(DEFAULT_HEADERS.getKey(), get(DEFAULT_HEADERS));
        validateQuery(DEFAULT_QUERY.getKey(), get(DEFAULT_QUERY));
    }

    Duration timeout() {
        return timeout;
    }

    OpenAIClient createClient() {
        OpenAIOkHttpClient.Builder builder =
                OpenAIOkHttpClient.builder()
                        .baseUrl(get(AZURE_ENDPOINT))
                        .credential(AzureApiKeyCredential.create(get(API_KEY)))
                        .azureServiceVersion(AzureOpenAIServiceVersion.fromString(get(API_VERSION)))
                        .azureUrlPathMode(AzureUrlPathMode.valueOf(get(AZURE_URL_PATH_MODE)))
                        .timeout(OpenAIChatCompletionsUtils.toSdkTimeout(timeout))
                        .maxRetries(get(MAX_RETRIES));
        if (get(DEFAULT_HEADERS) != null) {
            get(DEFAULT_HEADERS).forEach(builder::putHeader);
        }
        if (get(DEFAULT_QUERY) != null) {
            get(DEFAULT_QUERY).forEach(builder::putQueryParam);
        }
        return builder.build();
    }

    static void validateHeaders(String key, Map<?, ?> headers) {
        if (headers == null) {
            return;
        }
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<?, ?> entry : headers.entrySet()) {
            Object name = entry.getKey();
            if (!(name instanceof String) || !HEADER_NAME.matcher((String) name).matches()) {
                throw new IllegalArgumentException(key + ": invalid HTTP header name");
            }
            if ("api-key".equalsIgnoreCase((String) name)) {
                throw new IllegalArgumentException(key + ": set api-key using api_key");
            }
            if (!names.add((String) name)) {
                throw new IllegalArgumentException(key + ": duplicate HTTP header name");
            }
            // Reject values unsupported by either transport before an SDK error can echo them.
            Object value = entry.getValue();
            if (!(value instanceof String)
                    || !HEADER_VALUE.matcher((String) value).matches()
                    || !value.equals(((String) value).trim())) {
                throw new IllegalArgumentException(key + ": invalid HTTP header value");
            }
        }
    }

    static void validateQuery(String key, Map<?, ?> query) {
        if (query == null) {
            return;
        }
        for (Map.Entry<?, ?> entry : query.entrySet()) {
            if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof String)) {
                throw new IllegalArgumentException(key + ": expected string names and values");
            }
            // The native structured output check must use the same version as the request.
            if ("api-version".equalsIgnoreCase((String) entry.getKey())) {
                throw new IllegalArgumentException(key + ": set api-version using api_version");
            }
        }
    }

    private static Map<String, Object> connectionArguments(Map<String, Object> arguments) {
        Map<String, Object> options = arguments == null ? Map.of() : arguments;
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
