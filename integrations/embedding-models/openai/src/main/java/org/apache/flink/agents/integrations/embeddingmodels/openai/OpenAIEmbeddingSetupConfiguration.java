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
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetupConfiguration;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Initialization parameters for {@link OpenAIEmbeddingModelSetup}. The {@code connection} option is
 * inherited from {@link BaseEmbeddingModelSetupConfiguration}. Entries of {@code additional_kwargs}
 * named {@code model}, {@code encoding_format}, or {@code dimensions} override the named parameters
 * and are validated like them; an {@code input} entry is rejected. Other entries, such as {@code
 * user}, are sent as request body properties.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class OpenAIEmbeddingSetupConfiguration extends BaseEmbeddingModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OPENAI_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .required()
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

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "Additional OpenAI request body parameters overriding named setup"
                                    + " parameters.")
                    .build();

    /** Named request parameters; {@code additional_kwargs} entries override them. */
    static final List<ResourceOption<?>> MODEL_OPTIONS =
            List.of(MODEL, ENCODING_FORMAT, DIMENSIONS);

    /** Parameters one request accepts. */
    private static final Set<String> REQUEST_KEYS =
            Set.of(
                    MODEL.getKey(),
                    ENCODING_FORMAT.getKey(),
                    DIMENSIONS.getKey(),
                    ADDITIONAL_KWARGS.getKey());

    private OpenAIEmbeddingSetupConfiguration(Map<String, Object> arguments) {
        super(checkModel(mergeModelParameters(arguments)));
        if (get(MODEL).isBlank()) {
            throw new IllegalArgumentException("Embedding model setup model must not be blank.");
        }
        checkAdditionalKwargsKeys(get(ADDITIONAL_KWARGS));
    }

    static OpenAIEmbeddingSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new OpenAIEmbeddingSetupConfiguration(arguments == null ? Map.of() : arguments);
    }

    /**
     * Validates per-call overrides by the rules of the setup's parameters, without the setup's own
     * values. Entries of {@code additional_kwargs} named like a request parameter are lifted out of
     * it, and values are returned converted, such as a {@code Long} {@code dimensions} to an {@code
     * Integer}. Unknown keys are rejected, naming the key but not its value.
     */
    static Map<String, Object> checkOverrides(Map<String, Object> parameters) {
        if (parameters == null || parameters.isEmpty()) {
            return Map.of();
        }
        for (String key : parameters.keySet()) {
            if (key == null || !REQUEST_KEYS.contains(key)) {
                // Name only the key; a value may be a credential.
                throw new IllegalArgumentException("Unknown embedding parameter: " + key);
            }
        }
        Map<String, Object> overrides = new HashMap<>(parameters);
        String extrasKey = ADDITIONAL_KWARGS.getKey();
        if (overrides.containsKey(extrasKey)) {
            Map<String, Object> extras = parse(ADDITIONAL_KWARGS, overrides.get(extrasKey));
            checkAdditionalKwargsKeys(extras);
        }
        overrides = checkModel(mergeModelParameters(overrides));
        for (ResourceOption<?> option : MODEL_OPTIONS) {
            String key = option.getKey();
            if (overrides.containsKey(key)) {
                overrides.put(key, parse(option, overrides.get(key)));
            }
        }
        Object model = overrides.get(MODEL.getKey());
        if (model != null && ((String) model).isBlank()) {
            throw new IllegalArgumentException("Embedding model setup model must not be blank.");
        }
        return overrides;
    }

    /** Rejects {@code additional_kwargs} keys that are not strings or that name the input. */
    static void checkAdditionalKwargsKeys(Map<?, ?> extras) {
        for (Object key : extras.keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException("additional_kwargs: expected string keys");
            }
            if ("input".equals(key)) {
                throw new IllegalArgumentException(
                        "additional_kwargs: 'input' is set by embed() and cannot be overridden");
            }
        }
    }

    /**
     * Returns the request parameters of the setup: {@code model} and {@code encoding_format},
     * {@code dimensions} when set, and a copy of {@code additional_kwargs} when it is not empty.
     */
    Map<String, Object> modelParameters() {
        Map<String, Object> parameters = new HashMap<>();
        for (ResourceOption<?> option : MODEL_OPTIONS) {
            Object value = get(option);
            if (value != null) {
                parameters.put(option.getKey(), value);
            }
        }
        Map<String, Object> additionalKwargs = get(ADDITIONAL_KWARGS);
        if (!additionalKwargs.isEmpty()) {
            parameters.put(ADDITIONAL_KWARGS.getKey(), new HashMap<>(additionalKwargs));
        }
        return parameters;
    }

    private static Map<String, Object> checkModel(Map<String, Object> arguments) {
        // ResourceConfiguration converts values to strings; the model must already be one.
        Object model = arguments.get(MODEL.getKey());
        if (model != null && !(model instanceof String)) {
            throw new IllegalArgumentException(MODEL.getKey() + ": expected a string");
        }
        return arguments;
    }

    /**
     * Lifts {@code additional_kwargs} entries named like a request parameter out of the map, so
     * they override that parameter.
     */
    static Map<String, Object> mergeModelParameters(Map<String, Object> arguments) {
        Object raw = arguments.get(ADDITIONAL_KWARGS.getKey());
        if (!(raw instanceof Map)) {
            return arguments;
        }
        Map<?, ?> extras = new HashMap<>((Map<?, ?>) raw);
        Map<String, Object> merged = new HashMap<>(arguments);
        for (ResourceOption<?> option : MODEL_OPTIONS) {
            String key = option.getKey();
            if (extras.containsKey(key)) {
                merged.put(key, extras.remove(key));
            }
        }
        merged.put(ADDITIONAL_KWARGS.getKey(), extras);
        return merged;
    }
}
