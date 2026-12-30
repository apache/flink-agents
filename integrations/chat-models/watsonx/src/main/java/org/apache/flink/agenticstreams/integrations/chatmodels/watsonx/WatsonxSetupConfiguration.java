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
package org.apache.flink.agenticstreams.integrations.chatmodels.watsonx;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.List;
import java.util.Map;

/** Initialization parameters for {@link WatsonxChatModelSetup}. */
@Stable(since = ApiVersions.V1_0_0)
public final class WatsonxSetupConfiguration extends BaseChatModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.WATSONX_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue(WatsonxChatModelSetup.DEFAULT_MODEL)
                    .constraint(new NonBlank())
                    .description("watsonx.ai model ID. Omit or set to null to use the default.")
                    .build();

    public static final ResourceOption<Double> TEMPERATURE =
            ResourceOption.builder("temperature", Double.class)
                    .constraint(NumericRange.closed(0.0, 2.0))
                    .description(
                            "Sampling temperature between 0 and 2 inclusive. Omit to use the model default.")
                    .build();

    public static final ResourceOption<Integer> MAX_COMPLETION_TOKENS =
            ResourceOption.builder("max_completion_tokens", Integer.class)
                    .constraint(NumericRange.closed(0, Integer.MAX_VALUE))
                    .description(
                            "Maximum completion tokens. Zero uses the model's configured maximum.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Boolean> EXTRACT_REASONING =
            ResourceOption.builder("extract_reasoning", Boolean.class)
                    .defaultValue(false)
                    .description("Extract reasoning blocks from the response text.")
                    .build();

    private WatsonxSetupConfiguration(Map<String, Object> arguments) {
        super(arguments, List.of(MODEL, TEMPERATURE, MAX_COMPLETION_TOKENS, EXTRACT_REASONING));
        WatsonxChatModelConnection.checkRequestParameters(get(ADDITIONAL_KWARGS));
    }

    static WatsonxSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new WatsonxSetupConfiguration(arguments);
    }
}
