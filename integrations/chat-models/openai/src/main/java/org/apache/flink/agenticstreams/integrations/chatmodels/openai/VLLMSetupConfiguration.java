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
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.List;
import java.util.Map;

/** vLLM requires a served model and does not send OpenAI's storage default. */
@Stable(since = ApiVersions.V1_0_0)
public final class VLLMSetupConfiguration extends OpenAICompatibleSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.VLLM_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("Model name served by the vLLM server.")
                    .build();

    public static final ResourceOption<Integer> MAX_COMPLETION_TOKENS =
            OpenAICompletionsSetupConfiguration.MAX_COMPLETION_TOKENS;

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Double> TOP_P =
            ResourceOption.builder("top_p", Double.class)
                    .constraint(NumericRange.openClosed(0.0, 1.0))
                    .description("Nucleus sampling probability. Omit to use the model default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<String> REASONING_EFFORT =
            OpenAICompletionsSetupConfiguration.REASONING_EFFORT;

    private static final List<ResourceOption<?>> MODEL_OPTIONS =
            modelOptions(MODEL, TOP_P, MAX_COMPLETION_TOKENS, REASONING_EFFORT);

    VLLMSetupConfiguration(Map<String, Object> arguments) {
        super(arguments, MODEL, MODEL_OPTIONS);
    }
}
