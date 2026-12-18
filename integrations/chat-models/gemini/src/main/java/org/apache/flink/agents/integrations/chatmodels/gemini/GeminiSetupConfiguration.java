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

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.HashMap;
import java.util.Map;

/** Initialization parameters for {@link GeminiChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class GeminiSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.GEMINI_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue("gemini-3.1-pro-preview")
                    .description(
                            "Gemini model name. An omitted or null model uses the setup default.")
                    .build();

    public static final ResourceOption<Double> TEMPERATURE =
            ResourceOption.builder("temperature", Double.class)
                    .constraint(NumericRange.closed(0.0, 2.0))
                    .description("Sampling temperature. Omit to use the model default.")
                    .build();

    // Keep the setup's Long representation, bounded by the SDK's Integer field.
    public static final ResourceOption<Long> MAX_OUTPUT_TOKENS =
            ResourceOption.builder("max_output_tokens", Long.class)
                    .defaultValue(1024L)
                    .constraint(NumericRange.closed(1L, (long) Integer.MAX_VALUE))
                    .description("Maximum number of tokens to generate.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description("Additional Gemini parameters: top_k, top_p and stop_sequences.")
                    .build();

    private GeminiSetupConfiguration(Map<String, Object> arguments) {
        super(arguments);
        if (get(MODEL).isBlank()) {
            throw new IllegalArgumentException("Chat model setup model must not be blank.");
        }
        validateAdditionalKwargs(get(ADDITIONAL_KWARGS));
    }

    static GeminiSetupConfiguration fromArguments(Map<String, Object> arguments) {
        Object model = arguments.get(MODEL.getKey());
        if (model != null && !(model instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        // A null model selects the same default as an omitted model.
        if (model == null && arguments.containsKey(MODEL.getKey())) {
            arguments = new HashMap<>(arguments);
            arguments.remove(MODEL.getKey());
        }
        return new GeminiSetupConfiguration(arguments);
    }

    static void validateAdditionalKwargs(Map<?, ?> kwargs) {
        for (Object key : kwargs.keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException("additional_kwargs: expected string keys");
            }
        }
    }
}
