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

package org.apache.flink.agents.api.chat.model;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.NonBlank;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.prompt.Prompt;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Common chat setup parameters. Provider configurations inherit these declarations and add their
 * own options and RESOURCE_NAME. This shared configuration does not identify a concrete resource.
 *
 * <p>Model defaults remain the responsibility of the provider setup.
 */
@Stable(since = ApiVersions.V1_0_0)
public class BaseChatModelSetupConfiguration extends ResourceConfiguration {

    public static final ResourceOption<String> CONNECTION =
            ResourceOption.builder("connection", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("Referenced connection resource name.")
                    .build();

    public static final ResourceOption<Object> PROMPT =
            ResourceOption.builder("prompt", Object.class)
                    .description("Prompt object or referenced prompt resource name.")
                    .build();

    public static final ResourceOption<List<String>> TOOLS =
            listOption("tools", List.of(), "Tool resource names.");

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<List<String>> SUBAGENTS =
            listOption("subagents", List.of(), "Agent resource names available for delegation.");

    public static final ResourceOption<List<String>> SKILLS =
            listOption("skills", null, "Explicit skill names from loaded skill metadata.");

    public static final ResourceOption<List<String>> ALLOWED_COMMANDS =
            listOption(
                    "allowed_commands",
                    List.of(),
                    "Commands permitted by the skill execution policy.");

    public static final ResourceOption<List<String>> ALLOWED_SCRIPT_DIRS =
            listOption(
                    "allowed_script_dirs",
                    List.of(),
                    "Script directories permitted by the skill execution policy.");

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<StructuredOutputStrategy> STRUCTURED_OUTPUT_STRATEGY =
            ResourceOption.builder("structured_output_strategy", StructuredOutputStrategy.class)
                    .defaultValue(StructuredOutputStrategy.AUTO)
                    .description("Policy for applying an output schema.")
                    .build();

    @SuppressWarnings("unchecked")
    public static final ResourceOption<Map<String, Object>> ADDITIONAL_KWARGS =
            ResourceOption.builder(
                            "additional_kwargs", (Class<Map<String, Object>>) (Class<?>) Map.class)
                    .defaultValue(Map.of())
                    .description("Additional model parameters supplied at setup initialization.")
                    .build();

    private static final List<String> RESERVED_PARAMETERS =
            List.of("messages", TOOLS.getKey(), "output_schema");

    private static final List<ResourceOption<?>> COMMON_OPTIONS =
            List.of(
                    CONNECTION,
                    PROMPT,
                    TOOLS,
                    SUBAGENTS,
                    SKILLS,
                    ALLOWED_COMMANDS,
                    ALLOWED_SCRIPT_DIRS,
                    STRUCTURED_OUTPUT_STRATEGY);

    private final List<ResourceOption<?>> options;

    /** Parse all supplied arguments, rejecting keys not declared by the concrete configuration. */
    protected BaseChatModelSetupConfiguration(Map<String, Object> arguments) {
        this(arguments, List.of());
    }

    /**
     * Declare the provider options that can be overridden on each call. Entries in {@code
     * additional_kwargs} take precedence over matching setup options before validation.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    protected BaseChatModelSetupConfiguration(
            Map<String, Object> arguments, List<ResourceOption<?>> options) {
        super(setupArguments(arguments, options));
        this.options = List.copyOf(options);
        for (ResourceOption<List<String>> option :
                List.of(TOOLS, SUBAGENTS, SKILLS, ALLOWED_COMMANDS, ALLOWED_SCRIPT_DIRS)) {
            List<?> values = get(option);
            if (values != null && values.stream().anyMatch(value -> !(value instanceof String))) {
                throw new IllegalArgumentException(
                        option.getKey() + ": expected a list of strings");
            }
        }
        Object prompt = get(PROMPT);
        if (prompt != null && !(prompt instanceof String) && !(prompt instanceof Prompt)) {
            throw new IllegalArgumentException("prompt: expected a Prompt or resource name");
        }
    }

    private static Map<String, Object> setupArguments(
            Map<String, Object> arguments, List<ResourceOption<?>> options) {
        Object connection = arguments.get(CONNECTION.getKey());
        if (connection != null && !(connection instanceof String)) {
            throw new IllegalArgumentException("connection: expected a string");
        }
        // TODO: Drop the empty-options guard once all providers declare their request options.
        if (options.isEmpty()) {
            return arguments;
        }
        return applyAdditionalKwargs(arguments, options);
    }

    private static void checkReservedParameters(Map<?, ?> parameters) {
        for (String key : RESERVED_PARAMETERS) {
            if (parameters.containsKey(key)) {
                throw new IllegalArgumentException("Model parameters cannot contain " + key);
            }
        }
    }

    private static Map<String, Object> applyAdditionalKwargs(
            Map<String, Object> arguments, List<ResourceOption<?>> options) {
        String key = ADDITIONAL_KWARGS.getKey();
        Object raw = arguments.getOrDefault(key, Map.of());
        if (!(raw instanceof Map)) {
            throw new IllegalArgumentException(key + ": expected a map with string keys");
        }
        Map<?, ?> extras = new HashMap<>((Map<?, ?>) raw);
        if (extras.containsKey(key)) {
            throw new IllegalArgumentException(key + " cannot contain " + key);
        }
        checkReservedParameters(extras);
        for (Object name : extras.keySet()) {
            if (!(name instanceof String)) {
                throw new IllegalArgumentException(key + ": expected string keys");
            }
        }
        Map<String, Object> merged = new HashMap<>(arguments);
        for (ResourceOption<?> option : options) {
            String name = option.getKey();
            if (extras.containsKey(name)) {
                merged.put(name, extras.remove(name));
            }
            // Only the effective setup model can select its default with an explicit null.
            if ("model".equals(name) && option.getDefaultValue() != null) {
                merged.remove(name, null);
            }
        }
        merged.put(key, extras);
        return merged;
    }

    Map<String, Object> modelParameters() {
        Map<String, Object> parameters = new HashMap<>(get(ADDITIONAL_KWARGS));
        for (ResourceOption<?> option : options) {
            Object value = get(option);
            if (value != null) {
                parameters.put(option.getKey(), value);
            }
        }
        return parameters;
    }

    /** Convert only supplied request options. Providers may validate additional constraints. */
    @Experimental(since = ApiVersions.V1_0_0)
    protected Map<String, Object> parseParameters(Map<String, Object> arguments) {
        // TODO: Remove this bypass once all providers use shared override validation.
        if (options.isEmpty()) {
            return arguments;
        }
        if (arguments.containsKey(ADDITIONAL_KWARGS.getKey())) {
            throw new IllegalArgumentException(
                    ADDITIONAL_KWARGS.getKey() + " is only allowed during setup initialization.");
        }
        checkReservedParameters(arguments);
        Map<String, Object> overrides = new HashMap<>(arguments);
        for (ResourceOption<?> option : options) {
            String key = option.getKey();
            if (arguments.containsKey(key)) {
                overrides.put(key, ResourceConfiguration.parse(option, arguments.get(key)));
            }
        }
        return overrides;
    }

    /** Parse the shared configuration, rejecting unknown parameters. */
    static BaseChatModelSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new BaseChatModelSetupConfiguration(arguments);
    }

    /**
     * Parse only shared options, leaving provider-specific arguments to the provider. Provider
     * arguments remain in the descriptor for the provider constructor.
     */
    static BaseChatModelSetupConfiguration extractCommonConfiguration(
            Map<String, Object> arguments) {
        Map<String, Object> common = new HashMap<>();
        for (ResourceOption<?> option : COMMON_OPTIONS) {
            if (arguments.containsKey(option.getKey())) {
                common.put(option.getKey(), arguments.get(option.getKey()));
            }
        }
        return fromArguments(common);
    }

    @SuppressWarnings("unchecked")
    private static <T> ResourceOption<List<T>> listOption(
            String key, List<T> defaultValue, String description) {
        return ResourceOption.builder(key, (Class<List<T>>) (Class<?>) List.class)
                .defaultValue(defaultValue)
                .description(description)
                .build();
    }
}
