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

package org.apache.flink.agenticstreams.integrations.embeddingmodels.bedrock;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Initialization parameters for {@link BedrockEmbeddingModelSetup}. The Titan V2 request supports
 * only {@code model} and {@code dimensions} as overrides.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class BedrockEmbeddingSetupConfiguration extends BaseEmbeddingModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.BEDROCK_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue("amazon.titan-embed-text-v2:0")
                    .constraint(new NonBlank())
                    .description(
                            "Bedrock model ID; requests use the Titan Text Embeddings V2 format."
                                    + " Null uses the default.")
                    .build();

    public static final ResourceOption<Integer> DIMENSIONS =
            ResourceOption.builder("dimensions", Integer.class)
                    .constraint(new AllowedValues<>(Set.of(256, 512, 1024)))
                    .description(
                            "Output embedding size for Titan Text Embeddings V2; omitted uses the"
                                    + " model default.")
                    .build();

    private BedrockEmbeddingSetupConfiguration(Map<String, Object> arguments) {
        super(arguments, List.of(MODEL, DIMENSIONS));
        checkSupported(get(ADDITIONAL_KWARGS));
    }

    static BedrockEmbeddingSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new BedrockEmbeddingSetupConfiguration(arguments == null ? Map.of() : arguments);
    }

    @Override
    @Experimental(since = ApiVersions.V1_0_0)
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        Map<String, Object> overrides = super.parseParameters(arguments);
        checkSupported(overrides);
        return overrides;
    }

    private static void checkSupported(Map<String, Object> parameters) {
        for (String key : parameters.keySet()) {
            if (!MODEL.getKey().equals(key) && !DIMENSIONS.getKey().equals(key)) {
                throw new IllegalArgumentException(
                        "Unsupported Bedrock embedding parameter: " + key);
            }
        }
    }
}
