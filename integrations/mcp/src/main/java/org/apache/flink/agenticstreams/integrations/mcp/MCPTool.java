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

package org.apache.flink.agenticstreams.integrations.mcp;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.tools.MCPServerNameProvider;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolExecutionMetadataProvider;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.api.trace.ToolExecutionMetadataKeys;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * MCP tool definition that can be called directly.
 *
 * <p>This represents a single tool from an MCP server. It extends the base Tool class and delegates
 * actual execution to the MCP server.
 */
public class MCPTool extends Tool implements ToolExecutionMetadataProvider, MCPServerNameProvider {

    private static final String FIELD_MCP_SERVER = "mcpServer";
    private static final String FIELD_MCP_SERVER_NAME = "mcpServerName";

    @JsonProperty(FIELD_MCP_SERVER)
    private final MCPServer mcpServer;

    @JsonProperty(FIELD_MCP_SERVER_NAME)
    private final String mcpServerName;

    public MCPTool(ToolMetadata metadata, MCPServer mcpServer) {
        this(metadata, mcpServer, null);
    }

    /**
     * Create a new MCPTool.
     *
     * @param metadata The tool metadata
     * @param mcpServer The MCP server reference
     * @param mcpServerName The AgentPlan resource name of the MCP server, if known
     */
    @JsonCreator
    public MCPTool(
            @JsonProperty("metadata") ToolMetadata metadata,
            @JsonProperty(FIELD_MCP_SERVER) MCPServer mcpServer,
            @JsonProperty(FIELD_MCP_SERVER_NAME) String mcpServerName) {
        super(metadata);
        this.mcpServer = Objects.requireNonNull(mcpServer, "mcpServer cannot be null");
        this.mcpServerName = mcpServerName;
    }

    /** Returns a copy of this tool associated with the given MCP server resource name. */
    @JsonIgnore
    public MCPTool withMcpServerName(String mcpServerName) {
        return new MCPTool(metadata, mcpServer, mcpServerName);
    }

    @Override
    @JsonIgnore
    public ToolType getToolType() {
        return ToolType.MCP;
    }

    /**
     * Call the MCP tool with the given parameters.
     *
     * <p>The text of an error result ({@code isError}) returned by the MCP server is shown to the
     * model. For any other failure, such as a lost connection or a JSON-RPC error, the model sees
     * only that the call failed, and the reason is kept in {@link ToolResponse#getError()}.
     *
     * @param parameters The tool parameters
     * @return The tool response
     */
    @Override
    public ToolResponse call(ToolParameters parameters) {
        try {
            Map<String, Object> arguments = new HashMap<>();
            for (String paramName : parameters.getParameterNames()) {
                arguments.put(paramName, parameters.getParameter(paramName));
            }

            List<DataContentBlock> blocks = mcpServer.callTool(metadata.getName(), arguments);

            return ToolResponse.success(blocks);
        } catch (MCPServer.ToolErrorException e) {
            return ToolResponse.error(
                    "Error calling MCP tool '" + metadata.getName() + "': " + e.getMessage());
        } catch (Exception e) {
            return ToolResponse.error(e)
                    .withBlocks(
                            List.of(
                                    new TextBlock(
                                            "Error calling MCP tool '"
                                                    + metadata.getName()
                                                    + "'.")));
        }
    }

    /**
     * Get the MCP server associated with this tool.
     *
     * @return The MCP server
     */
    @JsonIgnore
    public MCPServer getMcpServer() {
        return mcpServer;
    }

    /** Returns the AgentPlan resource name of the MCP server, if available. */
    @Override
    public String getMcpServerName() {
        return mcpServerName;
    }

    @Override
    public Map<String, Object> getToolExecutionMetadata(ToolParameters parameters) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (mcpServerName != null) {
            metadata.put(ToolExecutionMetadataKeys.MCP_SERVER, mcpServerName);
        }
        return metadata;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        MCPTool mcpTool = (MCPTool) o;
        return Objects.equals(metadata, mcpTool.metadata)
                && Objects.equals(mcpServer, mcpTool.mcpServer)
                && Objects.equals(mcpServerName, mcpTool.mcpServerName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(metadata, mcpServer, mcpServerName);
    }

    @Override
    public String toString() {
        return String.format(
                "MCPTool{name='%s', server='%s'}", metadata.getName(), mcpServer.getEndpoint());
    }
}
