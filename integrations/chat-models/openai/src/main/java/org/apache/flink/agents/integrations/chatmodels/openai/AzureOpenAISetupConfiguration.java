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
import org.apache.flink.agents.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agents.api.configuration.NonBlank;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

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

    public static final ResourceOption<Boolean> LOGPROBS =
            ResourceOption.builder("logprobs", Boolean.class)
                    .defaultValue(false)
                    .description("Return log probabilities for output tokens.")
                    .build();

    AzureOpenAISetupConfiguration(Map<String, Object> arguments) {
        super(
                arguments,
                List.of(
                        MODEL,
                        MODEL_OF_AZURE_DEPLOYMENT,
                        TEMPERATURE,
                        MAX_COMPLETION_TOKENS,
                        LOGPROBS));
    }
}
