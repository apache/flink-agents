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

package org.apache.flink.agenticstreams.api.yaml.spec;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.tools.ToolParameterInjection;
import org.apache.flink.agenticstreams.api.tools.ToolParameterSource;
import org.apache.flink.agenticstreams.api.yaml.Language;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Declarative function tool.
 *
 * <p>{@code parameter_types} is required when {@code type: java} and is forbidden otherwise (Python
 * tools are reflected from the callable signature).
 */
@JsonIgnoreProperties(ignoreUnknown = false)
@Internal
public final class ToolSpec {
    private static final ObjectMapper MAPPER = YamlMapper.create();
    private static final Set<String> INJECTION_SOURCES =
            Arrays.stream(ToolParameterSource.values())
                    .map(ToolParameterSource::getValue)
                    .collect(Collectors.toUnmodifiableSet());

    private final String name;
    private final String function;
    private final Language type;
    private final List<String> parameterTypes;
    private final Map<String, ToolParameterInjection> injectedArgs;
    private final List<String> preHooks;
    private final List<String> postHooks;

    public ToolSpec(
            String name,
            String function,
            Language type,
            List<String> parameterTypes,
            JsonNode injectedArgs) {
        this(name, function, type, parameterTypes, injectedArgs, List.of(), List.of());
    }

    @JsonCreator
    public ToolSpec(
            @JsonProperty(value = "name", required = true) String name,
            @JsonProperty(value = "function", required = true) String function,
            @JsonProperty("type") Language type,
            @JsonProperty("parameter_types")
                    @JsonSetter(nulls = Nulls.SET, contentNulls = Nulls.FAIL)
                    List<String> parameterTypes,
            @JsonProperty("injected_args") JsonNode injectedArgs,
            @JsonProperty("pre_hooks") List<String> preHooks,
            @JsonProperty("post_hooks") List<String> postHooks) {
        this.name = name;
        this.function = function;
        this.type = type;
        this.parameterTypes = parameterTypes;
        this.injectedArgs = parseInjectedArgs(injectedArgs);
        this.preHooks = preHooks == null ? List.of() : List.copyOf(preHooks);
        this.postHooks = postHooks == null ? List.of() : List.copyOf(postHooks);
    }

    public String getName() {
        return name;
    }

    public String getFunction() {
        return function;
    }

    public Language getType() {
        return type;
    }

    public List<String> getParameterTypes() {
        return parameterTypes;
    }

    public Map<String, ToolParameterInjection> getInjectedArgs() {
        return injectedArgs;
    }

    public List<String> getPreHooks() {
        return preHooks;
    }

    public List<String> getPostHooks() {
        return postHooks;
    }

    private static Map<String, ToolParameterInjection> parseInjectedArgs(JsonNode node) {
        if (node == null) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("'injected_args' must be an object.");
        }
        Map<String, ToolParameterInjection> result = new LinkedHashMap<>();
        node.fields()
                .forEachRemaining(
                        entry ->
                                result.put(
                                        entry.getKey(),
                                        parseInjectedArg(entry.getKey(), entry.getValue())));
        return Map.copyOf(result);
    }

    private static ToolParameterInjection parseInjectedArg(String name, JsonNode spec) {
        if (!spec.isObject()) {
            throw new IllegalArgumentException(
                    "Expected an injection object for injected_args." + name);
        }
        JsonNode source = spec.get("source");
        if (source != null
                && (!source.isTextual() || !INJECTION_SOURCES.contains(source.textValue()))) {
            throw new IllegalArgumentException(
                    "Invalid injected_args." + name + ".source: " + source);
        }
        try {
            return MAPPER.treeToValue(spec, ToolParameterInjection.class).withDefaultKey(name);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse injected_args." + name, e);
        }
    }
}
