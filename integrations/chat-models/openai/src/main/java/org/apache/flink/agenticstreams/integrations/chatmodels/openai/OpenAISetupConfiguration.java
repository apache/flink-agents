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

import java.util.List;
import java.util.Map;

/** Model, sampling and storage options shared by the two OpenAI APIs. */
@Stable(since = ApiVersions.V1_0_0)
public abstract class OpenAISetupConfiguration extends OpenAICompatibleSetupConfiguration {
    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue("gpt-6-luna")
                    .constraint(new NonBlank())
                    .description("OpenAI model name. Omit or set to null to use the default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Double> TOP_P =
            ResourceOption.builder("top_p", Double.class)
                    .constraint(NumericRange.closed(0.0, 1.0))
                    .description("Nucleus sampling probability. Omit to use the model default.")
                    .build();

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<Boolean> STORE =
            ResourceOption.builder("store", Boolean.class)
                    .defaultValue(false)
                    .description("Store the response for later retrieval.")
                    .build();

    OpenAISetupConfiguration(Map<String, Object> arguments, List<ResourceOption<?>> modelOptions) {
        super(arguments, MODEL, modelOptions);
    }
}
