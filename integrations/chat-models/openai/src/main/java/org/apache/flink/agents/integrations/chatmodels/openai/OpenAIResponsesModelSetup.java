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

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.tools.Tool;

import java.util.List;
import java.util.Map;

/**
 * Chat model setup for the OpenAI Responses API.
 *
 * <p>Responsible for providing per-chat configuration such as model, temperature, output token
 * limit, tool bindings, and Responses API-specific parameters. The setup delegates execution to
 * {@link OpenAIResponsesModelConnection}.
 *
 * <p>{@code max_output_tokens} is optional. When set, it must be greater than 0, and it is omitted
 * from the request when unset. The value is the Responses API output limit: it counts visible
 * output tokens and reasoning tokens together. The setup reads {@code max_output_tokens} only.
 *
 * <p>{@code reasoning} is an optional map of Responses reasoning options such as {@code effort} and
 * {@code summary}. A per-call value replaces the entire map.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * public class MyAgent extends Agent {
 *   @ChatModelSetup
 *   public static ResourceDescriptor openAIResponses() {
 *     return ResourceDescriptor.Builder.newBuilder(OpenAIResponsesModelSetup.class.getName())
 *             .addInitialArgument("connection", "myOpenAIResponsesConnection")
 *             .addInitialArgument("model", "gpt-5")
 *             .addInitialArgument("max_output_tokens", 2048)
 *             .addInitialArgument("strict", true)
 *             .addInitialArgument("reasoning", Map.of("effort", "medium", "summary", "auto"))
 *             .addInitialArgument("store", true)
 *             .addInitialArgument("tools", List.of("getWeather", "searchDB"))
 *             .build();
 *   }
 * }
 * }</pre>
 */
public class OpenAIResponsesModelSetup extends BaseChatModelSetup {

    private final OpenAIResponsesSetupConfiguration configuration;

    public OpenAIResponsesModelSetup(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                new OpenAIResponsesSetupConfiguration(configurationArguments(descriptor)));
    }

    private OpenAIResponsesModelSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            OpenAIResponsesSetupConfiguration configuration) {
        super(descriptor, resourceContext, configuration);
        this.configuration = configuration;
        this.model = configuration.model();
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        return super.chat(messages, tools, configuration.parseOverrides(modelParams), outputSchema);
    }

    @Override
    public Map<String, Object> getParameters() {
        return configuration.modelParameters();
    }
}
