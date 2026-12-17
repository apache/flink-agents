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
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.EFFORT;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MAX_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MODEL;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.STOP_SEQUENCES;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.STRICT_TOOLS;

/**
 * Chat model setup for the Anthropic Messages API.
 *
 * <p>Responsible for providing per-chat configuration such as model, effort, max_tokens, tool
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
 *             .addInitialArgument("effort", "high")
 *             .addInitialArgument("max_tokens", 2048)
 *             .addInitialArgument("strict_tools", true)
 *             .addInitialArgument("tools", List.of("convertTemperature", "calculateBMI"))
 *             .addInitialArgument("stop_sequences", List.of("END"))
 *             .build();
 *   }
 * }
 * }</pre>
 */
public class AnthropicChatModelSetup extends BaseChatModelSetup {

    private final String effort;
    private final Long maxTokens;
    private final List<String> stopSequences;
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
        this.effort = configuration.get(EFFORT);
        this.maxTokens = configuration.get(MAX_TOKENS);
        List<String> stops = configuration.get(STOP_SEQUENCES);
        this.stopSequences = stops == null ? null : List.copyOf(stops);
        this.strictTools = configuration.get(STRICT_TOOLS);
        this.additionalArguments = copyArguments(configuration.get(ADDITIONAL_KWARGS));
    }

    // Descriptors and each getParameters() result can be mutated independently.
    private static <K> Map<K, Object> copyArguments(Map<K, ?> arguments) {
        Map<K, Object> copy = new HashMap<>();
        arguments.forEach((key, value) -> copy.put(key, copyValue(value)));
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map) {
            return copyArguments((Map<?, ?>) value);
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            ((List<?>) value).forEach(item -> copy.add(copyValue(item)));
            return copy;
        }
        return value;
    }

    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(MODEL.getKey(), model);
        parameters.put(MAX_TOKENS.getKey(), maxTokens);
        if (effort != null) {
            parameters.put(EFFORT.getKey(), effort);
        }
        if (stopSequences != null) {
            parameters.put(STOP_SEQUENCES.getKey(), new ArrayList<>(stopSequences));
        }
        parameters.put(STRICT_TOOLS.getKey(), strictTools);
        if (!additionalArguments.isEmpty()) {
            parameters.put(ADDITIONAL_KWARGS.getKey(), copyArguments(additionalArguments));
        }
        return parameters;
    }
}
