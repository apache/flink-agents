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
package org.apache.flink.agenticstreams.integrations.chatmodels.watsonx;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.utils.StringValidationUtils;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/** Initialization parameters for {@link WatsonxChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class WatsonxConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.WATSONX_CONNECTION;

    public static final ResourceOption<String> URL =
            ResourceOption.builder("url", String.class)
                    .required()
                    .description("watsonx.ai service endpoint. Falls back to WATSONX_URL.")
                    .build();

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .description(
                            "IBM Cloud API key or WATSONX_API_KEY. Use either api_key or token.")
                    .build();

    public static final ResourceOption<String> TOKEN =
            ResourceOption.builder("token", String.class)
                    .description("Bearer token or WATSONX_TOKEN. Use either token or api_key.")
                    .build();

    public static final ResourceOption<String> PROJECT_ID =
            ResourceOption.builder("project_id", String.class)
                    .description(
                            "Project ID or WATSONX_PROJECT_ID. Use either project_id or space_id.")
                    .build();

    public static final ResourceOption<String> SPACE_ID =
            ResourceOption.builder("space_id", String.class)
                    .description(
                            "Deployment space ID or WATSONX_SPACE_ID. Use either space_id or project_id.")
                    .build();

    public static final ResourceOption<String> API_VERSION =
            ResourceOption.builder("api_version", String.class)
                    .defaultValue("2025-04-23")
                    .description("watsonx.ai REST API version date.")
                    .build();

    public static final ResourceOption<String> IAM_URL =
            ResourceOption.builder("iam_url", String.class)
                    .defaultValue("https://iam.cloud.ibm.com")
                    .description("IAM endpoint used to exchange an API key for a token.")
                    .build();

    public static final ResourceOption<Duration> REQUEST_TIMEOUT =
            ResourceOption.builder("request_timeout", Duration.class)
                    .defaultValue(Duration.ofSeconds(120))
                    .description(
                            "Positive HTTP request timeout. Unitless integers are milliseconds.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .defaultValue(3)
                    .constraint(NumericRange.closed(0, Integer.MAX_VALUE))
                    .description(
                            "Maximum retries after the first attempt. Zero disables transient retries.")
                    .build();

    private WatsonxConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
        if (get(REQUEST_TIMEOUT).isZero() || get(REQUEST_TIMEOUT).isNegative()) {
            throw new IllegalArgumentException("request_timeout must be a positive duration.");
        }
        if (get(API_KEY) == null && get(TOKEN) == null) {
            throw new IllegalArgumentException(
                    "Missing watsonx.ai credentials. Set api_key or token.");
        }
        if (get(API_KEY) != null && get(TOKEN) != null) {
            throw new IllegalArgumentException(
                    "api_key and token cannot both be provided. Set exactly one.");
        }
        if (get(PROJECT_ID) == null && get(SPACE_ID) == null) {
            throw new IllegalArgumentException(
                    "Missing watsonx.ai project or space. Set project_id or space_id.");
        }
        if (get(PROJECT_ID) != null && get(SPACE_ID) != null) {
            throw new IllegalArgumentException(
                    "project_id and space_id cannot both be provided. Set exactly one.");
        }
    }

    static WatsonxConnectionConfiguration fromArguments(
            Map<String, Object> arguments, Function<String, String> environmentLookup) {
        Map<String, Object> resolved =
                arguments == null ? new HashMap<>() : new HashMap<>(arguments);
        // Resolve each option independently before checking mutually exclusive pairs.
        for (ResourceOption<String> option : List.of(URL, API_KEY, TOKEN, PROJECT_ID, SPACE_ID)) {
            String key = option.getKey();
            Object value = resolved.get(key);
            if (value != null && !(value instanceof String)) {
                throw new IllegalArgumentException(key + ": expected a string");
            }
            String text = (String) value;
            if (text == null || text.isBlank()) {
                text = environmentLookup.apply("WATSONX_" + key.toUpperCase(Locale.ROOT));
            }
            resolved.put(key, text == null || text.isBlank() ? null : text.trim());
        }
        for (ResourceOption<String> option : List.of(API_VERSION, IAM_URL)) {
            String key = option.getKey();
            if (resolved.containsKey(key)) {
                resolved.put(
                        key, StringValidationUtils.requireNonBlank(resolved.get(key), key).trim());
            }
        }
        for (ResourceOption<String> option : List.of(URL, IAM_URL)) {
            String key = option.getKey();
            String endpoint = (String) resolved.get(key);
            if (endpoint != null && endpoint.endsWith("/")) {
                int end = endpoint.length();
                while (end > 0 && endpoint.charAt(end - 1) == '/') {
                    end--;
                }
                resolved.put(
                        key,
                        StringValidationUtils.requireNonBlank(endpoint.substring(0, end), key));
            }
        }
        return new WatsonxConnectionConfiguration(resolved);
    }
}
