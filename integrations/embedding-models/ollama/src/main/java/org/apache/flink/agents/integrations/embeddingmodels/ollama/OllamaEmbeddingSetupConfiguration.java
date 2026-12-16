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

package org.apache.flink.agents.integrations.embeddingmodels.ollama;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetupConfiguration;
import org.apache.flink.agents.api.resource.ResourceName;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Initialization parameters for {@link OllamaEmbeddingModelSetup}. The {@code connection} option is
 * inherited from {@link BaseEmbeddingModelSetupConfiguration}; an omitted or null {@code model}
 * uses {@code nomic-embed-text}. Entries of {@code additional_kwargs} named {@code model}, {@code
 * truncate}, or {@code keep_alive} override the named parameters.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class OllamaEmbeddingSetupConfiguration extends BaseEmbeddingModelSetupConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OLLAMA_SETUP;

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .defaultValue("nomic-embed-text")
                    .description("Ollama embedding model name. Null uses the default.")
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
                            "Duration string or seconds to keep the model loaded; null uses the"
                                    + " server default.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description("Additional Ollama parameters overriding named setup parameters.")
                    .build();

    /** Named parameters sent with each request; additional_kwargs entries override them. */
    private static final List<ResourceOption<?>> MODEL_OPTIONS =
            List.of(MODEL, TRUNCATE, KEEP_ALIVE);

    private OllamaEmbeddingSetupConfiguration(Map<String, Object> arguments) {
        super(normalizeModel(mergeModelParameters(arguments)));
        if (get(MODEL).isBlank()) {
            throw new IllegalArgumentException("Embedding model setup model must not be blank.");
        }
        validateKeepAlive(get(KEEP_ALIVE));
        for (Object key : get(ADDITIONAL_KWARGS).keySet()) {
            if (!(key instanceof String)) {
                throw new IllegalArgumentException("additional_kwargs: expected string keys");
            }
        }
    }

    static OllamaEmbeddingSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new OllamaEmbeddingSetupConfiguration(arguments == null ? Map.of() : arguments);
    }

    /**
     * Returns the request parameters of the setup: the {@code additional_kwargs} entries with the
     * effective named parameters, omitting those without a value.
     */
    Map<String, Object> modelParameters() {
        Map<String, Object> parameters = new HashMap<>(get(ADDITIONAL_KWARGS));
        for (ResourceOption<?> option : MODEL_OPTIONS) {
            Object value = get(option);
            if (value != null) {
                parameters.put(option.getKey(), value);
            } else {
                parameters.remove(option.getKey());
            }
        }
        return parameters;
    }

    /** Largest numeric keep_alive magnitude: Ollama's Go duration is int64 nanoseconds. */
    static final long MAX_KEEP_ALIVE_SECONDS = 9_223_372_036L;

    /**
     * Checks that a keep_alive value is null, a non-blank duration string, or a finite number of
     * seconds whose absolute value is at most {@value #MAX_KEEP_ALIVE_SECONDS}.
     */
    static void validateKeepAlive(Object keepAlive) {
        if (keepAlive == null) {
            return;
        }
        if (keepAlive instanceof String) {
            if (((String) keepAlive).isBlank()) {
                throw new IllegalArgumentException(
                        KEEP_ALIVE.getKey() + ": expected a non-blank duration");
            }
            return;
        }
        if (!(keepAlive instanceof Number)
                || !Double.isFinite(((Number) keepAlive).doubleValue())) {
            throw new IllegalArgumentException(
                    KEEP_ALIVE.getKey() + ": expected a duration string or number of seconds");
        }
        if (new BigDecimal(keepAlive.toString())
                        .abs()
                        .compareTo(BigDecimal.valueOf(MAX_KEEP_ALIVE_SECONDS))
                > 0) {
            throw new IllegalArgumentException(
                    KEEP_ALIVE.getKey()
                            + ": expected at most "
                            + MAX_KEEP_ALIVE_SECONDS
                            + " seconds in absolute value, got "
                            + keepAlive);
        }
    }

    /**
     * Converts a validated keep_alive value to the duration string Ollama expects; null stays null.
     */
    static String toDuration(Object keepAlive) {
        validateKeepAlive(keepAlive);
        if (keepAlive instanceof Number) {
            return new BigDecimal(keepAlive.toString()).stripTrailingZeros().toPlainString() + "s";
        }
        return (String) keepAlive;
    }

    private static Map<String, Object> normalizeModel(Map<String, Object> arguments) {
        if (!arguments.containsKey(MODEL.getKey())) {
            return arguments;
        }
        Object model = arguments.get(MODEL.getKey());
        if (model != null && !(model instanceof String)) {
            throw new IllegalArgumentException(MODEL.getKey() + ": expected a string");
        }
        if (model != null) {
            return arguments;
        }
        // Embedding setups treat an explicit null model like an omitted one.
        Map<String, Object> normalized = new HashMap<>(arguments);
        normalized.remove(MODEL.getKey());
        return normalized;
    }

    private static Map<String, Object> mergeModelParameters(Map<String, Object> arguments) {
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
