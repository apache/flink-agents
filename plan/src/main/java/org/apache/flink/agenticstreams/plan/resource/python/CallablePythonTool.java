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

import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import pemja.core.object.PyObject;

import java.util.HashMap;
import java.util.Map;

/** Synchronous proxy for a tool owned by the Python resource cache. */
public class CallablePythonTool extends Tool implements PythonResourceWrapper {
    private static final String GET_JAVA_TOOL_META =
            "python_java_utils.get_java_tool_metadata_from_tool";
    private static final String INVOKE_PYTHON_TOOL =
            "python_java_utils.invoke_python_tool_instance";
    private final PyObject tool;
    private final PythonResourceAdapter adapter;
    private boolean closed;

    /** Resolve a custom tool from the Python cache of the declaring scope. */
    public static CallablePythonTool fromCache(
            String name, PythonResourceAdapter adapter, ResourceContext context) throws Exception {
        PyObject handle = adapter.getResource(name, ResourceType.TOOL.getValue());
        try {
            var tool = new CallablePythonTool(adapter, handle);
            tool.setResourceContext(context);
            return tool;
        } catch (Throwable failure) {
            try {
                handle.close();
            } catch (Throwable closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    protected CallablePythonTool(PythonResourceAdapter adapter, PyObject tool) {
        super(getToolMetadata(adapter, tool));
        this.tool = tool;
        this.adapter = adapter;
    }

    @SuppressWarnings("unchecked")
    private static ToolMetadata getToolMetadata(PythonResourceAdapter adapter, PyObject tool) {
        Map<String, String> metadata =
                (Map<String, String>) adapter.invoke(GET_JAVA_TOOL_META, tool);
        return new ToolMetadata(
                metadata.get("name"), metadata.get("description"), metadata.get("inputSchema"));
    }

    @Override
    public ToolResponse call(ToolParameters parameters) {
        Map<String, Object> kwargs = new HashMap<>();
        for (String paramName : parameters.getParameterNames()) {
            kwargs.put(paramName, parameters.getParameter(paramName));
        }
        Object result = adapter.invoke(INVOKE_PYTHON_TOOL, tool, kwargs);
        return PythonToolResultConverter.fromBridgeResult(result);
    }

    @Override
    public Object getPythonResource() {
        return tool;
    }

    @Override
    public PythonResourceAdapter getPythonResourceAdapter() {
        return adapter;
    }

    @Override
    public void setMetricGroup(FlinkAgentsMetricGroup metricGroup) {
        super.setMetricGroup(metricGroup);
        setPythonResourceMetricGroup(metricGroup);
    }

    @Override
    public ToolType getToolType() {
        return ToolType.REMOTE_FUNCTION;
    }

    @Override
    public void close() throws Exception {
        if (closed) {
            return;
        }
        closed = true;
        tool.close();
    }
}
