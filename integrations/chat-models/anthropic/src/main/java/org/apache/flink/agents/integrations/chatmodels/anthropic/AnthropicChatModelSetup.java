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

import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.ADDITIONAL_KWARGS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.JSON_PREFILL;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MAX_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MODEL;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.STRICT_TOOLS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.TEMPERATURE;

/**
 * Chat model setup for the Anthropic Messages API.
 *
 * <p>Responsible for providing per-chat configuration such as model, temperature, max_tokens, tool
 * bindings, and additional Anthropic parameters. The setup delegates execution to {@link
 * AnthropicChatModelConnection}.
 *
 * <p>See {@link AnthropicSetupConfiguration} for model defaults, generation options and shared
 * setup parameters.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * public class MyAgent extends Agent {
 *   @ChatModelSetup
 *   public static ResourceDescriptor anthropic() {
 *     return ResourceDescriptor.Builder.newBuilder(AnthropicChatModelSetup.class.getName())
 *             .addInitialArgument("connection", "myAnthropicConnection")
 *             .addInitialArgument("model", "claude-sonnet-4-6")
 *             .addInitialArgument("temperature", 0.3d)
 *             .addInitialArgument("max_tokens", 2048)
 *             .addInitialArgument("strict_tools", true)
 *             .addInitialArgument("tools", List.of("convertTemperature", "calculateBMI"))
 *             .addInitialArgument(
 *                     "additional_kwargs",
 *                     Map.of("top_k", 40, "top_p", 0.9))
 *             .build();
 *   }
 * }
 * }</pre>
 */
public class AnthropicChatModelSetup extends BaseChatModelSetup {

    private final Double temperature;
    private final Long maxTokens;
    private final Boolean jsonPrefill;
    private final Boolean strictTools;
    private final Map<String, Object> additionalArguments;

    public AnthropicChatModelSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                AnthropicSetupConfiguration.fromArguments(
                        descriptor.getInitialArguments() == null
                                ? Map.of()
                                : configurationArguments(descriptor)));
    }

    private AnthropicChatModelSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            AnthropicSetupConfiguration configuration) {
        super(descriptor, resourceContext, configuration);
        this.model = configuration.get(MODEL);
        this.temperature = configuration.get(TEMPERATURE);
        this.maxTokens = configuration.get(MAX_TOKENS);
        this.jsonPrefill = configuration.get(JSON_PREFILL);
        this.strictTools = configuration.get(STRICT_TOOLS);
        this.additionalArguments = copyArguments(configuration.get(ADDITIONAL_KWARGS));
    }

    private static Map<String, Object> copyArguments(Map<String, Object> arguments) {
        Map<String, Object> copy = new HashMap<>(arguments);
        Object stops = arguments.get("stop_sequences");
        if (stops instanceof List) {
            copy.put("stop_sequences", new ArrayList<>((List<?>) stops));
        }
        return copy;
    }

    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(MODEL.getKey(), model);
        parameters.put(TEMPERATURE.getKey(), temperature);
        parameters.put(MAX_TOKENS.getKey(), maxTokens);
        parameters.put(JSON_PREFILL.getKey(), jsonPrefill);
        parameters.put(STRICT_TOOLS.getKey(), strictTools);
        if (!additionalArguments.isEmpty()) {
            parameters.put(ADDITIONAL_KWARGS.getKey(), copyArguments(additionalArguments));
        }
        return parameters;
    }
}
