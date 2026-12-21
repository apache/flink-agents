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

package org.apache.flink.agents.integrations.embeddingmodels.openai;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.NonBlank;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetupConfiguration;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Initialization parameters for {@link OpenAIEmbeddingModelSetup}. Entries of {@code
 * additional_kwargs} named {@code model}, {@code encoding_format}, or {@code dimensions} override
 * the named parameters before validation. Other entries, such as {@code user}, are request body
 * properties. Neither the input nor connection settings can be supplied as request parameters.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class OpenAIEmbeddingSetupConfiguration extends BaseEmbeddingModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OPENAI_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("OpenAI embedding model name, such as text-embedding-3-small.")
                    .build();

    public static final ResourceOption<String> ENCODING_FORMAT =
            ResourceOption.builder("encoding_format", String.class)
                    .defaultValue("float")
                    .constraint(new AllowedValues<>(Set.of("float", "base64")))
                    .description(
                            "Format OpenAI returns the embeddings in: float or base64; base64"
                                    + " responses are decoded.")
                    .build();

    public static final ResourceOption<Integer> DIMENSIONS =
            ResourceOption.builder("dimensions", Integer.class)
                    .constraint(NumericRange.atLeast(1))
                    .description(
                            "Number of dimensions of the output embeddings; omitted uses the"
                                    + " model default.")
                    .build();

    private OpenAIEmbeddingSetupConfiguration(Map<String, Object> arguments) {
        super(arguments, List.of(MODEL, ENCODING_FORMAT, DIMENSIONS));
        OpenAIEmbeddingModelConnection.rejectConnectionOptions(get(ADDITIONAL_KWARGS));
    }

    static OpenAIEmbeddingSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new OpenAIEmbeddingSetupConfiguration(arguments == null ? Map.of() : arguments);
    }

    @Override
    @Experimental(since = ApiVersions.V1_0_0)
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        Map<String, Object> overrides = super.parseParameters(arguments);
        OpenAIEmbeddingModelConnection.rejectConnectionOptions(overrides);
        return overrides;
    }
}
