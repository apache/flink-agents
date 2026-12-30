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
package org.apache.flink.agenticstreams.plan.resource.python;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.flink.agenticstreams.api.tools.MCPServerNameProvider;
import org.apache.flink.agenticstreams.api.tools.ToolExecutionMetadataProvider;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.api.trace.ToolExecutionMetadataKeys;
import pemja.core.object.PyObject;

import javax.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/** A Python tool with the identity of its declaring MCP server. */
public class PythonMCPTool extends CallablePythonTool
        implements ToolExecutionMetadataProvider, MCPServerNameProvider {
    @Nullable private final String mcpServerName;

    public PythonMCPTool(PythonResourceAdapter adapter, PyObject tool) {
        this(adapter, tool, null);
    }

    public PythonMCPTool(
            PythonResourceAdapter adapter, PyObject tool, @Nullable String mcpServerName) {
        super(adapter, tool);
        this.mcpServerName = mcpServerName;
    }

    @Override
    public ToolType getToolType() {
        return ToolType.MCP;
    }

    @Override
    @JsonIgnore
    @Nullable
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
}
