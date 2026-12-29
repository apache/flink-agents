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
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Initialization parameters for {@link VLLMChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class VLLMConnectionConfiguration extends OpenAICompatibleConnectionConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.VLLM_CONNECTION;

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .defaultValue(VLLMChatModelConnection.DEFAULT_VLLM_API_KEY)
                    .description("Key configured by the vLLM server. Defaults to a placeholder.")
                    .build();

    public static final ResourceOption<String> API_BASE_URL =
            ResourceOption.builder("api_base_url", String.class)
                    .defaultValue(VLLMChatModelConnection.DEFAULT_VLLM_API_BASE_URL)
                    .description("Base URL of the vLLM server.")
                    .build();

    VLLMConnectionConfiguration(Map<String, Object> arguments) {
        super(withoutBlankCredentials(arguments), API_KEY, API_BASE_URL);
    }

    private static Map<String, Object> withoutBlankCredentials(Map<String, Object> arguments) {
        Map<String, Object> options =
                arguments == null ? new HashMap<>() : new HashMap<>(arguments);
        for (ResourceOption<String> option : List.of(API_KEY, API_BASE_URL)) {
            Object value = options.get(option.getKey());
            if (value == null || (value instanceof String && ((String) value).isBlank())) {
                options.remove(option.getKey());
            }
        }
        return options;
    }
}
