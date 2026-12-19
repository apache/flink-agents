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

package org.apache.flink.agents.integrations.embeddingmodels.bedrock;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetupConfiguration;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Initialization parameters for {@link BedrockEmbeddingModelSetup}. The {@code connection} option
 * is inherited from {@link BaseEmbeddingModelSetupConfiguration}.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class BedrockEmbeddingSetupConfiguration extends BaseEmbeddingModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.BEDROCK_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue("amazon.titan-embed-text-v2:0")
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
        super(normalizeModel(arguments));
        // Keep rejecting extras until the setup consumes the inherited option.
        if (arguments.containsKey(ADDITIONAL_KWARGS.getKey())) {
            throw new IllegalArgumentException(
                    "Unknown resource parameter: " + ADDITIONAL_KWARGS.getKey());
        }
        if (get(MODEL).isBlank()) {
            throw new IllegalArgumentException("Embedding model setup model must not be blank.");
        }
    }

    static BedrockEmbeddingSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new BedrockEmbeddingSetupConfiguration(arguments == null ? Map.of() : arguments);
    }

    private static Map<String, Object> normalizeModel(Map<String, Object> arguments) {
        if (!arguments.containsKey(MODEL.getKey())) {
            return arguments;
        }
        Object model = arguments.get(MODEL.getKey());
        if (model != null && !(model instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        if (model != null) {
            return arguments;
        }
        // Embedding setups treat an explicit null model like an omitted one.
        Map<String, Object> normalized = new HashMap<>(arguments);
        normalized.remove(MODEL.getKey());
        return normalized;
    }
}
