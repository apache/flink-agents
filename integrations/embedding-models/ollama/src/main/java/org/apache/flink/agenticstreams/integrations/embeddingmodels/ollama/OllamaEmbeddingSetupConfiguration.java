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

package org.apache.flink.agenticstreams.integrations.embeddingmodels.ollama;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.List;
import java.util.Map;

/**
 * Initialization parameters for {@link OllamaEmbeddingModelSetup}. Entries of {@code
 * additional_kwargs} named {@code model}, {@code truncate}, or {@code keep_alive} override the
 * named parameters before validation. An omitted or null setup model uses {@code nomic-embed-text}.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class OllamaEmbeddingSetupConfiguration extends BaseEmbeddingModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OLLAMA_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue("nomic-embed-text")
                    .constraint(new NonBlank())
                    .description("Ollama embedding model name. Null at setup uses the default.")
                    .build();

    public static final ResourceOption<Boolean> TRUNCATE =
            ResourceOption.builder("truncate", Boolean.class)
                    .defaultValue(true)
                    .description(
                            "Whether Ollama truncates inputs that exceed the model's context"
                                    + " length; if false, such inputs fail.")
                    .build();

    public static final ResourceOption<Object> KEEP_ALIVE =
            ResourceOption.builder("keep_alive", Object.class)
                    .description(
                            "Duration string or finite number of seconds to keep the model loaded;"
                                    + " null uses the server default.")
                    .build();

    private OllamaEmbeddingSetupConfiguration(Map<String, Object> arguments) {
        super(arguments, List.of(MODEL, TRUNCATE, KEEP_ALIVE));
        validateKeepAlive(get(KEEP_ALIVE));
    }

    static OllamaEmbeddingSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new OllamaEmbeddingSetupConfiguration(arguments == null ? Map.of() : arguments);
    }

    @Override
    @Experimental(since = ApiVersions.V1_0_0)
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        Map<String, Object> parameters = super.parseParameters(arguments);
        validateKeepAlive(parameters.get(KEEP_ALIVE.getKey()));
        return parameters;
    }

    /**
     * Checks that a keep_alive value is null, a string, or a finite number of seconds. Ollama
     * validates the duration itself.
     */
    static void validateKeepAlive(Object keepAlive) {
        if (keepAlive != null
                && !(keepAlive instanceof String)
                && (!(keepAlive instanceof Number)
                        || !Double.isFinite(((Number) keepAlive).doubleValue()))) {
            throw new IllegalArgumentException(
                    KEEP_ALIVE.getKey() + ": expected a duration string or number of seconds");
        }
    }
}
