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
package org.apache.flink.agents.integrations.chatmodels.gemini;

import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiSetupConfiguration.ADDITIONAL_KWARGS;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiSetupConfiguration.MAX_OUTPUT_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiSetupConfiguration.MODEL;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiSetupConfiguration.TEMPERATURE;

/**
 * Chat model setup for the Google Gemini {@code generateContent} API.
 *
 * <p>See {@link GeminiSetupConfiguration} for the required connection, model defaults, optional
 * sampling parameters and shared chat setup options.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @ChatModelSetup
 * public static ResourceDescriptor gemini() {
 *     return ResourceDescriptor.Builder.newBuilder(GeminiChatModelSetup.class.getName())
 *             .addInitialArgument("connection", "myGeminiConnection")
 *             .addInitialArgument("model", "gemini-3.1-pro-preview")
 *             .addInitialArgument("max_output_tokens", 2048)
 *             .addInitialArgument("tools", List.of("getWeather"))
 *             .build();
 * }
 * }</pre>
 */
public class GeminiChatModelSetup extends BaseChatModelSetup {
    private final Double temperature;
    private final Long maxOutputTokens;
    private final Map<String, Object> additionalArguments;

    public GeminiChatModelSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                GeminiSetupConfiguration.fromArguments(
                        descriptor.getInitialArguments() == null
                                ? Map.of()
                                : configurationArguments(descriptor)));
    }

    private GeminiChatModelSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            GeminiSetupConfiguration configuration) {
        super(descriptor, resourceContext, configuration);
        this.model = configuration.get(MODEL);
        this.temperature = configuration.get(TEMPERATURE);
        this.maxOutputTokens = configuration.get(MAX_OUTPUT_TOKENS);
        this.additionalArguments = copyAdditionalArguments(configuration.get(ADDITIONAL_KWARGS));
    }

    private static Map<String, Object> copyAdditionalArguments(Map<String, Object> arguments) {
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
        if (temperature != null) {
            parameters.put(TEMPERATURE.getKey(), temperature);
        }
        parameters.put(MAX_OUTPUT_TOKENS.getKey(), maxOutputTokens);
        if (!additionalArguments.isEmpty()) {
            parameters.put(
                    ADDITIONAL_KWARGS.getKey(), copyAdditionalArguments(additionalArguments));
        }
        return parameters;
    }
}
