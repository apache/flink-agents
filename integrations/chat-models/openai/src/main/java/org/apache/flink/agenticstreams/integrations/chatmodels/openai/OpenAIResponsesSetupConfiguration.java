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
package org.apache.flink.agenticstreams.integrations.chatmodels.openai;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Initialization parameters for {@link OpenAIResponsesModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class OpenAIResponsesSetupConfiguration extends OpenAISetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.OPENAI_RESPONSES_SETUP;

    public static final ResourceOption<Integer> MAX_OUTPUT_TOKENS =
            ResourceOption.builder("max_output_tokens", Integer.class)
                    .constraint(NumericRange.atLeast(1))
                    .description("Maximum number of generated tokens, including reasoning tokens.")
                    .build();

    public static final ResourceOption<String> INSTRUCTIONS =
            ResourceOption.builder("instructions", String.class)
                    .description("System-level instructions for the response.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> REASONING =
            ResourceOption.builder("reasoning", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .description("Responses reasoning options, including effort and summary.")
                    .build();

    private static final List<ResourceOption<?>> MODEL_OPTIONS =
            modelOptions(MODEL, TOP_P, STORE, MAX_OUTPUT_TOKENS, INSTRUCTIONS, REASONING);

    OpenAIResponsesSetupConfiguration(Map<String, Object> arguments) {
        super(arguments, MODEL_OPTIONS);
        validateReasoning(get(REASONING));
    }

    @Override
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        Map<String, Object> overrides = super.parseParameters(arguments);
        validateReasoning((Map<?, ?>) overrides.get(REASONING.getKey()));
        return overrides;
    }

    private static void validateReasoning(Map<?, ?> reasoning) {
        if (reasoning == null) {
            return;
        }
        for (Object key : reasoning.keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException("reasoning: expected string keys");
            }
        }
        validateField(reasoning, "effort", REASONING_EFFORTS);
        validateField(reasoning, "summary", Set.of("auto", "concise", "detailed"));
    }

    private static void validateField(Map<?, ?> reasoning, String field, Set<String> allowed) {
        Object value = reasoning.get(field);
        if (reasoning.containsKey(field)
                && (!(value instanceof String) || !allowed.contains(value))) {
            throw new IllegalArgumentException(
                    "reasoning." + field + ": expected one of " + allowed);
        }
    }
}
