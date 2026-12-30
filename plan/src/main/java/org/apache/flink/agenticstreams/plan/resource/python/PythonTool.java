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

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Model-facing definition of a Python tool without an execution handle. */
public final class PythonTool extends Tool {
    public PythonTool(JsonNode metadata) throws IOException {
        super(readMetadata(metadata));
    }

    /** Flatten a Java tool definition for Python's read_java_tool_metadata. */
    public static Map<String, String> toPythonMetadata(ToolMetadata metadata) {
        Map<String, String> result = new HashMap<>();
        result.put("name", metadata.getName());
        result.put("description", metadata.getDescription());
        result.put("inputSchema", metadata.getInputSchema());
        return result;
    }

    /** Read the model-facing metadata shared by Python function tools and custom tools. */
    public static ToolMetadata readMetadata(JsonNode metadata) throws IOException {
        if (metadata == null || !metadata.isObject()) {
            throw new IOException("Python tool 'metadata' must be an object.");
        }
        if (!metadata.path("name").isTextual()) {
            throw new IOException("Python tool metadata 'name' must be a string.");
        }
        if (!metadata.path("description").isTextual()) {
            throw new IOException("Python tool metadata 'description' must be a string.");
        }
        if (!metadata.path("args_schema").isObject()) {
            throw new IOException("Python tool metadata 'args_schema' must be an object.");
        }
        return new ToolMetadata(
                metadata.get("name").textValue(),
                metadata.get("description").textValue(),
                metadata.get("args_schema").toString());
    }

    @Override
    public ToolType getToolType() {
        return ToolType.REMOTE_FUNCTION;
    }

    @Override
    public ToolResponse call(ToolParameters parameters) {
        throw new UnsupportedOperationException(
                "Custom Python tool '" + getName() + "' must be executed by the Python runtime.");
    }
}
