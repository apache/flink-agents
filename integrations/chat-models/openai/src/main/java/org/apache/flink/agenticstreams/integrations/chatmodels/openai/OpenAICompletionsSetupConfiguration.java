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
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.List;
import java.util.Map;

/** Initialization parameters for {@link OpenAICompletionsSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class OpenAICompletionsSetupConfiguration extends OpenAISetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP;

    public static final ResourceOption<Integer> MAX_COMPLETION_TOKENS =
            ResourceOption.builder("max_completion_tokens", Integer.class)
                    .constraint(NumericRange.atLeast(1))
                    .description("Maximum number of generated tokens, including reasoning tokens.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<String> REASONING_EFFORT =
            ResourceOption.builder("reasoning_effort", String.class)
                    .constraint(new AllowedValues<>(REASONING_EFFORTS))
                    .description("Reasoning effort for models that support it.")
                    .build();

    private static final List<ResourceOption<?>> MODEL_OPTIONS =
            modelOptions(MODEL, TOP_P, STORE, MAX_COMPLETION_TOKENS, REASONING_EFFORT);

    OpenAICompletionsSetupConfiguration(Map<String, Object> arguments) {
        super(arguments, MODEL_OPTIONS);
    }
}
