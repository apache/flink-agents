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

package org.apache.flink.agenticstreams.api.hooks;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import javax.annotation.Nullable;

import java.io.Serializable;
import java.util.List;
import java.util.regex.Pattern;

import static org.apache.flink.agenticstreams.api.utils.StringValidationUtils.optionalNonBlank;
import static org.apache.flink.agenticstreams.api.utils.StringValidationUtils.requireNonBlank;
import static org.apache.flink.agenticstreams.api.utils.StringValidationUtils.requireNonBlankStrings;

/** Immutable selection of resources to which a hook binding applies. */
@Experimental(since = ApiVersions.V1_0_0)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public final class HookTarget implements Serializable {
    private static final String FIELD_RESOURCE_TYPE = "resource_type";
    private static final String FIELD_NAMES = "names";
    private static final String FIELD_PATTERN = "pattern";
    private static final String FIELD_MCP_SERVER = "mcp_server";

    private final ResourceType resourceType;
    private final List<String> names;

    @Nullable
    @JsonProperty(FIELD_PATTERN)
    private final String pattern;

    @Nullable private transient volatile Pattern compiledPattern;

    @Nullable
    @JsonProperty(FIELD_MCP_SERVER)
    private final String mcpServer;

    @JsonCreator
    private static HookTarget fromJson(
            @JsonProperty(FIELD_RESOURCE_TYPE) String resourceType,
            @JsonProperty(FIELD_NAMES) @Nullable List<String> names,
            @JsonProperty(FIELD_PATTERN) @Nullable String pattern,
            @JsonProperty(FIELD_MCP_SERVER) @Nullable String mcpServer) {
        return new HookTarget(
                ResourceType.fromValue(resourceType),
                names == null ? null : requireNonBlankStrings(names, FIELD_NAMES),
                optionalNonBlank(pattern, FIELD_PATTERN),
                optionalNonBlank(mcpServer, FIELD_MCP_SERVER));
    }

    private HookTarget(
            ResourceType resourceType,
            @Nullable List<String> names,
            @Nullable String pattern,
            @Nullable String mcpServer) {
        if (resourceType != ResourceType.TOOL && resourceType != ResourceType.CHAT_MODEL) {
            throw new IllegalArgumentException("Expected a tool or chat model hook target");
        }
        if (resourceType != ResourceType.TOOL && mcpServer != null) {
            throw new IllegalArgumentException("Only tool targets accept mcp_server");
        }
        if (names != null && (names.isEmpty() || pattern != null || mcpServer != null)) {
            throw new IllegalArgumentException(
                    "Expected nonempty names without pattern or mcp_server");
        }
        this.resourceType = resourceType;
        this.names = names == null ? List.of() : names;
        this.pattern = pattern;
        this.mcpServer = mcpServer;
    }

    @JsonProperty(FIELD_RESOURCE_TYPE)
    private String resourceType() {
        return resourceType.getValue();
    }

    @Internal
    public ResourceType targetType() {
        return resourceType;
    }

    /** Select all visible chat model setups. */
    @Experimental(since = ApiVersions.V1_0_0)
    public static HookTarget allChatModels() {
        return new HookTarget(ResourceType.CHAT_MODEL, null, null, null);
    }

    /** Select a nonempty list of exact chat model setup names. */
    @Experimental(since = ApiVersions.V1_0_0)
    public static HookTarget chatModels(List<String> names) {
        return new HookTarget(
                ResourceType.CHAT_MODEL, requireNonBlankStrings(names, FIELD_NAMES), null, null);
    }

    /** Select chat model setups whose full name matches the regular expression. */
    @Experimental(since = ApiVersions.V1_0_0)
    public static HookTarget chatModelsMatching(String pattern) {
        return matching(ResourceType.CHAT_MODEL, pattern, null);
    }

    /** Select all visible tools, including MCP and sub-agent tools. */
    public static HookTarget allTools() {
        return new HookTarget(ResourceType.TOOL, null, null, null);
    }

    /** Select a nonempty list of exact tool resource names. */
    public static HookTarget tools(List<String> names) {
        return new HookTarget(
                ResourceType.TOOL, requireNonBlankStrings(names, FIELD_NAMES), null, null);
    }

    /** Select tools whose full resource name matches the regular expression. */
    public static HookTarget toolsMatching(String pattern) {
        return matching(ResourceType.TOOL, pattern, null);
    }

    /** Select all tools discovered from the named MCP server. */
    public static HookTarget mcpTools(String serverName) {
        return new HookTarget(
                ResourceType.TOOL, null, null, requireNonBlank(serverName, FIELD_MCP_SERVER));
    }

    /** Select tools from the named MCP server whose full name matches the expression. */
    public static HookTarget mcpTools(String serverName, String pattern) {
        return matching(ResourceType.TOOL, pattern, requireNonBlank(serverName, FIELD_MCP_SERVER));
    }

    private static HookTarget matching(
            ResourceType type, String pattern, @Nullable String mcpServer) {
        HookTarget target =
                new HookTarget(type, null, requireNonBlank(pattern, FIELD_PATTERN), mcpServer);
        // Validate local declarations. Plans may carry another language's regex.
        target.compiledPattern();
        return target;
    }

    private Pattern compiledPattern() {
        if (compiledPattern == null) {
            compiledPattern = Pattern.compile(pattern);
        }
        return compiledPattern;
    }

    @Internal
    public List<String> getNames() {
        return names;
    }

    @Internal
    @Nullable
    public String getMcpServer() {
        return mcpServer;
    }

    @Internal
    public boolean matches(String name, @Nullable String mcpServerName) {
        return (mcpServer == null || mcpServer.equals(mcpServerName))
                && (names.isEmpty() || names.contains(name))
                && (pattern == null || compiledPattern().matcher(name).matches());
    }

    @Override
    public String toString() {
        return String.format(
                "HookTarget{resourceType=%s, names=%s, pattern=%s, mcpServer=%s}",
                resourceType, names, pattern, mcpServer);
    }
}
