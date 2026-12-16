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

package org.apache.flink.agents.integrations.chatmodels.bedrock;

import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;

import java.util.HashMap;
import java.util.Map;

import static org.apache.flink.agents.integrations.chatmodels.bedrock.BedrockSetupConfiguration.MAX_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.bedrock.BedrockSetupConfiguration.MODEL;
import static org.apache.flink.agents.integrations.chatmodels.bedrock.BedrockSetupConfiguration.TEMPERATURE;

/**
 * Chat model setup for AWS Bedrock Converse API.
 *
 * <p>See {@link BedrockSetupConfiguration} for the required connection and model, optional sampling
 * temperature and token limit, and shared chat setup options. Omitted inference parameters are left
 * to the model.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @ChatModelSetup
 * public static ResourceDescriptor bedrockModel() {
 *     return ResourceDescriptor.Builder.newBuilder(BedrockChatModelSetup.class.getName())
 *             .addInitialArgument("connection", "bedrockConnection")
 *             .addInitialArgument("model", "us.anthropic.claude-sonnet-4-20250514-v1:0")
 *             .addInitialArgument("temperature", 0.1)
 *             .addInitialArgument("max_tokens", 4096)
 *             .build();
 * }
 * }</pre>
 */
public class BedrockChatModelSetup extends BaseChatModelSetup {

    private final Double temperature;
    private final Integer maxTokens;

    public BedrockChatModelSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                BedrockSetupConfiguration.fromArguments(
                        descriptor.getInitialArguments() == null
                                ? Map.of()
                                : configurationArguments(descriptor)));
    }

    private BedrockChatModelSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            BedrockSetupConfiguration configuration) {
        super(descriptor, resourceContext, configuration);
        this.temperature = configuration.get(TEMPERATURE);
        this.maxTokens = configuration.get(MAX_TOKENS);
        this.model = configuration.get(MODEL);
    }

    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> params = new HashMap<>();
        params.put(MODEL.getKey(), model);
        if (temperature != null) {
            params.put(TEMPERATURE.getKey(), temperature);
        }
        if (maxTokens != null) {
            params.put(MAX_TOKENS.getKey(), maxTokens);
        }
        return params;
    }
}
