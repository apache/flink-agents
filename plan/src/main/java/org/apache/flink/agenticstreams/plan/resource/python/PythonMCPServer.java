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
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.util.ExceptionUtils;
import pemja.core.object.PyObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

public class PythonMCPServer extends Resource implements PythonResourceWrapper {
    private final PyObject server;
    private final PythonResourceAdapter adapter;
    private boolean closed;

    /**
     * Creates a new PythonMCPServer.
     *
     * @param adapter Bridge to the Python scope that discovered the resources
     * @param server The Python MCP server instance
     * @param descriptor The resource descriptor
     * @param resourceContext The declaring Java scope
     */
    public PythonMCPServer(
            PythonResourceAdapter adapter,
            PyObject server,
            ResourceDescriptor descriptor,
            ResourceContext resourceContext) {
        super(descriptor, resourceContext);
        this.server = server;
        this.adapter = adapter;
    }

    public List<PythonMCPTool> listTools(String serverName) {
        return wrapResources(
                serverName,
                ResourceType.TOOL,
                tool -> new PythonMCPTool(adapter, tool, serverName));
    }

    public List<PythonMCPPrompt> listPrompts(String serverName) {
        return wrapResources(
                serverName, ResourceType.PROMPT, prompt -> new PythonMCPPrompt(adapter, prompt));
    }

    private <T> List<T> wrapResources(
            String serverName, ResourceType type, Function<PyObject, T> factory) {
        List<PyObject> handles = adapter.getMcpResources(serverName, type);
        try {
            List<T> proxies = new ArrayList<>(handles.size());
            for (PyObject handle : handles) {
                proxies.add(factory.apply(handle));
            }
            return proxies;
        } catch (Throwable failure) {
            // No proxy has escaped yet, including those created before the failure.
            for (PyObject handle : handles) {
                try {
                    handle.close();
                } catch (Throwable closeFailure) {
                    ExceptionUtils.firstOrSuppressed(closeFailure, failure);
                }
            }
            throw failure;
        }
    }

    @Override
    public Object getPythonResource() {
        return server;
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
    public ResourceType getResourceType() {
        return ResourceType.MCP_SERVER;
    }

    @Override
    public void close() throws Exception {
        if (closed || server == null) {
            return;
        }
        closed = true;
        server.close();
    }
}
