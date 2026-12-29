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
package org.apache.flink.agenticstreams.integrations.chatmodels.anthropic;

import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import java.util.Map;

import static org.apache.flink.agenticstreams.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MODEL;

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
    }
}
