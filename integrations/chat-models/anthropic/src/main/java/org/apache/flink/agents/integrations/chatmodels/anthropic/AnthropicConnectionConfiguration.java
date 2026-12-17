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
package org.apache.flink.agents.integrations.chatmodels.anthropic;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.utils.StringValidationUtils;

import java.time.Duration;
import java.util.Map;

/** Initialization parameters for {@link AnthropicChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class AnthropicConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.ANTHROPIC_CONNECTION;

    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .required()
                    .description("Non-blank Anthropic API key.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<String> BASE_URL =
            ResourceOption.builder("base_url", String.class)
                    .description("Base URL for this Anthropic client. Omit to use the SDK default.")
                    .build();

    public static final ResourceOption<Duration> TIMEOUT =
            ResourceOption.builder("timeout", Duration.class)
                    .description(
                            "Request timeout. Unitless integers are milliseconds. Zero disables timeouts. Omit for the SDK default.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .constraint(NumericRange.atLeast(0))
                    .description(
                            "Maximum SDK retries after the first attempt. Zero disables retries. Omit for the SDK default.")
                    .build();

    private AnthropicConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
        Duration timeout = get(TIMEOUT);
        if (timeout != null
                && (timeout.isNegative()
                        || timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0)) {
            throw new IllegalArgumentException(
                    "timeout must be between Duration.ZERO and Duration.ofMillis(Integer.MAX_VALUE).");
        }
    }

    static AnthropicConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        if (arguments == null) {
            arguments = Map.of();
        }
        StringValidationUtils.requireNonBlank(arguments.get(API_KEY.getKey()), API_KEY.getKey());
        StringValidationUtils.optionalNonBlank(arguments.get(BASE_URL.getKey()), BASE_URL.getKey());
        return new AnthropicConnectionConfiguration(arguments);
    }
}
