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
                    .description("Referenced connection resource name.")
                    .build();

    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .description("Model name; provider setups resolve their own defaults.")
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

    @Experimental(since = ApiVersions.V1_0_0)
    public static final ResourceOption<List<Object>> SKILLS_SOURCES =
            listOption("skills_sources", null, "Plan-time skill source declarations.");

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

    private static final List<ResourceOption<?>> COMMON_OPTIONS =
            List.of(
                    CONNECTION,
                    MODEL,
                    PROMPT,
                    TOOLS,
                    SUBAGENTS,
                    SKILLS,
                    SKILLS_SOURCES,
                    ALLOWED_COMMANDS,
                    ALLOWED_SCRIPT_DIRS,
                    STRUCTURED_OUTPUT_STRATEGY);

    /** Parse all supplied arguments, rejecting keys not declared by the concrete configuration. */
    protected BaseChatModelSetupConfiguration(Map<String, Object> arguments) {
        super(validateArgumentTypes(arguments));
        String model = get(MODEL);
        if (model != null && model.isBlank()) {
            throw new IllegalArgumentException("Chat model setup model must not be blank.");
        }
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

    /** Parse the shared configuration, rejecting unknown parameters. */
    public static BaseChatModelSetupConfiguration fromArguments(Map<String, Object> arguments) {
        return new BaseChatModelSetupConfiguration(arguments);
    }

    /**
     * Parse only the common arguments of a setup whose provider has not yet migrated its options.
     * Provider arguments remain in the descriptor for the provider constructor.
     */
    static BaseChatModelSetupConfiguration extractCommonConfiguration(
            Map<String, Object> arguments) {
        // TODO: Remove with BaseChatModelSetup's descriptor constructor after callers migrate.
        Map<String, Object> common = new HashMap<>();
        for (ResourceOption<?> option : COMMON_OPTIONS) {
            if (arguments.containsKey(option.getKey())) {
                common.put(option.getKey(), arguments.get(option.getKey()));
            }
        }
        return fromArguments(common);
    }

    private static Map<String, Object> validateArgumentTypes(Map<String, Object> arguments) {
        // ResourceConfiguration converts strings; resource references and model names must
        // retain their declared type rather than silently accepting a numeric name.
        for (ResourceOption<String> option : List.of(CONNECTION, MODEL)) {
            Object value = arguments.get(option.getKey());
            if (value != null && !(value instanceof String)) {
                throw new IllegalArgumentException(option.getKey() + ": expected a string");
            }
        }
        return arguments;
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
