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

package org.apache.flink.agents.api.embedding.model;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;

import javax.annotation.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Common embedding model setup parameters. Provider configurations inherit these declarations and
 * add their own options and RESOURCE_NAME. This shared configuration does not identify a concrete
 * resource.
 *
 * <p>Providers declare {@code model} as a string option with a {@link
 * org.apache.flink.agents.api.configuration.NonBlank} constraint. Its default and requiredness
 * depend on the provider.
 */
@Stable(since = ApiVersions.V1_0_0)
public class BaseEmbeddingModelSetupConfiguration extends ResourceConfiguration {

    public static final ResourceOption<String> CONNECTION =
            ResourceOption.builder("connection", String.class)
                    .required()
                    .description("Referenced embedding model connection resource name.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description(
                            "Additional embedding parameters supplied at setup initialization.")
                    .build();

    private final List<ResourceOption<?>> requestOptions;

    /** Parse a setup without request options. It does not accept {@code additional_kwargs}. */
    protected BaseEmbeddingModelSetupConfiguration(Map<String, Object> arguments) {
        this(arguments, List.of());
    }

    /**
     * Declare the options sent to the connection. Each must be a non-reserved option declared on
     * this configuration. Matching setup extras override named options before conversion and
     * validation. Other extras remain available to the provider.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    protected BaseEmbeddingModelSetupConfiguration(
            Map<String, Object> arguments, List<ResourceOption<?>> requestOptions) {
        this(arguments, requestOptions, false);
    }

    // TODO: Remove this overload once OpenAI and Ollama use the shared request options.
    @Internal
    protected BaseEmbeddingModelSetupConfiguration(
            Map<String, Object> arguments,
            List<ResourceOption<?>> requestOptions,
            boolean providerHandlesAdditionalKwargs) {
        super(setupArguments(arguments, requestOptions, providerHandlesAdditionalKwargs));
        this.requestOptions = List.copyOf(requestOptions);
        // get() verifies the exact declaration, not just a matching key.
        this.requestOptions.forEach(this::get);
        if (get(CONNECTION).isBlank()) {
            throw new IllegalArgumentException(
                    "Embedding model setup connection must not be blank.");
        }
    }

    /** Parse the shared configuration, rejecting unknown parameters. */
    static BaseEmbeddingModelSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new BaseEmbeddingModelSetupConfiguration(arguments);
    }

    /**
     * Extracts and validates only the {@link #CONNECTION} option without modifying the arguments.
     *
     * <p>Descriptor-based setups parse provider options separately. For Python-backed setups, the
     * Java wrapper must not reject a raw {@code model} value that Python overrides through {@code
     * additional_kwargs}.
     */
    @Internal
    public static BaseEmbeddingModelSetupConfiguration extractCommonConfiguration(
            @Nullable Map<String, Object> arguments) {
        Map<String, Object> common = new HashMap<>();
        if (arguments != null && arguments.containsKey(CONNECTION.getKey())) {
            common.put(CONNECTION.getKey(), arguments.get(CONNECTION.getKey()));
        }
        return fromArguments(common);
    }

    private static Map<String, Object> setupArguments(
            Map<String, Object> arguments,
            List<ResourceOption<?>> options,
            boolean providerHandlesAdditionalKwargs) {
        // ResourceConfiguration converts values to strings; a resource reference must keep its
        // declared type rather than silently accepting a number as a name.
        Object connection = arguments.get(CONNECTION.getKey());
        if (connection != null && !(connection instanceof String)) {
            throw new IllegalArgumentException(CONNECTION.getKey() + ": expected a string");
        }
        String extrasKey = ADDITIONAL_KWARGS.getKey();
        if (options.isEmpty()) {
            if (!providerHandlesAdditionalKwargs && arguments.containsKey(extrasKey)) {
                throw new IllegalArgumentException(
                        extrasKey + " is not supported by this embedding setup.");
            }
            return arguments;
        }
        Object raw = arguments.getOrDefault(extrasKey, Map.of());
        if (!(raw instanceof Map)) {
            throw new IllegalArgumentException(extrasKey + ": expected a map");
        }
        Map<?, ?> extras = new HashMap<>((Map<?, ?>) raw);
        extras.keySet().forEach(BaseEmbeddingModelSetupConfiguration::checkRequestKey);
        Map<String, Object> merged = new HashMap<>(arguments);
        for (ResourceOption<?> option : options) {
            String key = option.getKey();
            checkRequestKey(key);
            if (extras.containsKey(key)) {
                merged.put(key, extras.remove(key));
            }
            // Only at initialization can a null model select the provider default.
            if ("model".equals(key) && option.getDefaultValue() != null) {
                merged.remove(key, null);
            }
        }
        merged.put(extrasKey, extras);
        return merged;
    }

    private static void checkRequestKey(Object key) {
        if (!(key instanceof String)) {
            throw new IllegalArgumentException("additional_kwargs: expected string keys");
        }
        if (ADDITIONAL_KWARGS.getKey().equals(key)) {
            throw new IllegalArgumentException(
                    "additional_kwargs is only allowed at the top level of setup initialization.");
        }
        if (CONNECTION.getKey().equals(key)
                || "resource_context".equals(key)
                || "self".equals(key)
                || "content".equals(key)
                || "input".equals(key)) {
            throw new IllegalArgumentException("Embedding parameters cannot override " + key);
        }
    }

    Map<String, Object> requestParameters() {
        Map<String, Object> parameters = new HashMap<>(get(ADDITIONAL_KWARGS));
        for (ResourceOption<?> option : requestOptions) {
            Object value = get(option);
            if (value != null) {
                parameters.put(option.getKey(), value);
            }
        }
        return parameters;
    }

    /** Convert only supplied declared overrides. Providers may impose additional constraints. */
    @Experimental(since = ApiVersions.V1_0_0)
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        if (requestOptions.isEmpty()) {
            return arguments;
        }
        arguments.keySet().forEach(BaseEmbeddingModelSetupConfiguration::checkRequestKey);
        Map<String, Object> overrides = new HashMap<>(arguments);
        for (ResourceOption<?> option : requestOptions) {
            String key = option.getKey();
            if (arguments.containsKey(key)) {
                overrides.put(key, ResourceConfiguration.parse(option, arguments.get(key)));
            }
        }
        return overrides;
    }
}
