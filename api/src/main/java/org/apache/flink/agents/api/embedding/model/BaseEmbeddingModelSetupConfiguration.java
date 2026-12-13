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
 * <p>Model defaults remain the responsibility of the provider setup.
 */
@Stable(since = ApiVersions.V1_0_0)
public class BaseEmbeddingModelSetupConfiguration extends ResourceConfiguration {

    public static final ResourceOption<String> CONNECTION =
            ResourceOption.builder("connection", String.class)
                    .required()
                    .description("Referenced embedding model connection resource name.")
                    .build();

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .description("Model name; provider setups resolve their own defaults.")
                    .build();

    private static final List<ResourceOption<?>> COMMON_OPTIONS = List.of(CONNECTION, MODEL);

    /** Parse all supplied arguments, rejecting keys not declared by the concrete configuration. */
    protected BaseEmbeddingModelSetupConfiguration(Map<String, Object> arguments) {
        super(validateArgumentTypes(arguments));
        if (get(CONNECTION).isBlank()) {
            throw new IllegalArgumentException(
                    CONNECTION.getKey() + ": expected a non-blank resource name");
        }
        String model = get(MODEL);
        if (model != null && model.isBlank()) {
            throw new IllegalArgumentException("Embedding model setup model must not be blank.");
        }
    }

    /** Parse the shared configuration, rejecting unknown parameters. */
    public static BaseEmbeddingModelSetupConfiguration fromArguments(
            Map<String, Object> arguments) {
        return new BaseEmbeddingModelSetupConfiguration(arguments);
    }

    /**
     * Parse only the common arguments of a setup whose provider has not yet migrated its options.
     * Provider arguments remain in the descriptor for the provider constructor.
     */
    static BaseEmbeddingModelSetupConfiguration extractCommonConfiguration(
            @Nullable Map<String, Object> arguments) {
        // TODO: Remove with BaseEmbeddingModelSetup's descriptor constructor after callers migrate.
        Map<String, Object> common = new HashMap<>();
        if (arguments != null) {
            for (ResourceOption<?> option : COMMON_OPTIONS) {
                if (arguments.containsKey(option.getKey())) {
                    common.put(option.getKey(), arguments.get(option.getKey()));
                }
            }
        }
        return fromArguments(common);
    }

    private static Map<String, Object> validateArgumentTypes(Map<String, Object> arguments) {
        // ResourceConfiguration converts values to strings; resource references and model names
        // must keep their declared type rather than silently accepting a number as a name.
        for (ResourceOption<String> option : List.of(CONNECTION, MODEL)) {
            Object value = arguments.get(option.getKey());
            if (value != null && !(value instanceof String)) {
                throw new IllegalArgumentException(option.getKey() + ": expected a string");
            }
        }
        return arguments;
    }
}
