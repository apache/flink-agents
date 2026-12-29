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
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.List;
import java.util.Map;

/** Initialization parameters for {@link BedrockChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class BedrockSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.BEDROCK_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("Bedrock model or inference profile ID for Converse.")
                    .build();

    public static final ResourceOption<Double> TEMPERATURE =
            ResourceOption.builder("temperature", Double.class)
                    .constraint(NumericRange.closed(0.0, 1.0))
                    .description("Sampling temperature. Omit to use the model default.")
                    .build();

    public static final ResourceOption<Integer> MAX_TOKENS =
            ResourceOption.builder("max_tokens", Integer.class)
                    .constraint(NumericRange.atLeast(1))
                    .description("Maximum output tokens. Omit to use the model limit.")
                    .build();

    private BedrockSetupConfiguration(Map<String, Object> arguments) {
        super(arguments, List.of(MODEL, TEMPERATURE, MAX_TOKENS));
    }

    static BedrockSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new BedrockSetupConfiguration(arguments);
    }
}
