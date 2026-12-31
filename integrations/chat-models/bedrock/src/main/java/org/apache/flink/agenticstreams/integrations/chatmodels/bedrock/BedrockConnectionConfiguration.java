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

package org.apache.flink.agenticstreams.integrations.chatmodels.bedrock;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import software.amazon.awssdk.core.retry.RetryMode;

import java.util.Map;

/** Initialization parameters for {@link BedrockChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class BedrockConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.BEDROCK_CONNECTION;

    public static final ResourceOption<String> REGION =
            ResourceOption.builder("region", String.class)
                    .constraint(new NonBlank())
                    .description(
                            "AWS region for Bedrock. Omit to use the AWS SDK region provider chain.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .constraint(NumericRange.atLeast(0))
                    .description(
                            "Maximum SDK retries after the first Converse attempt. Omit to keep the SDK retry budget.")
                    .build();

    // As in the SDK's environment and profile settings, "adaptive" selects ADAPTIVE_V2.
    private static final Map<String, RetryMode> RETRY_MODES =
            Map.of(
                    "standard",
                    RetryMode.STANDARD,
                    "adaptive",
                    RetryMode.ADAPTIVE_V2,
                    "legacy",
                    RetryMode.LEGACY);

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<String> RETRY_MODE =
            ResourceOption.builder("retry_mode", String.class)
                    .constraint(new AllowedValues<>(RETRY_MODES.keySet()))
                    .description(
                            "AWS SDK retry strategy. Omit to keep the mode resolved by the SDK.")
                    .build();

    private BedrockConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
    }

    RetryMode retryMode() {
        String mode = get(RETRY_MODE);
        return mode == null ? null : RETRY_MODES.get(mode);
    }

    static BedrockConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        if (arguments == null) {
            arguments = Map.of();
        }
        if (arguments.containsKey("model")) {
            throw new IllegalArgumentException(
                    "Set model on BedrockChatModelSetup or pass it to chat().");
        }
        return new BedrockConnectionConfiguration(arguments);
    }
}
