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
package org.apache.flink.agenticstreams.runtime.python.utils;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQueryResult;
import org.apache.flink.agenticstreams.plan.resource.python.PythonMCPTool;
import org.apache.flink.agenticstreams.plan.resource.python.PythonObjectScope;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;
import pemja.core.object.PyObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class PythonResourceAdapterImpl implements PythonResourceAdapter {

    static final String PYTHON_MODULE_PREFIX = "python_java_utils.";

    static final String GET_RESOURCE = PYTHON_MODULE_PREFIX + "get_resource";

    static final String CALL_METHOD = PYTHON_MODULE_PREFIX + "call_method";

    static final String SET_METRIC_GROUP = PYTHON_MODULE_PREFIX + "set_metric_group";

    static final String FROM_JAVA_TOOL = PYTHON_MODULE_PREFIX + "from_java_tool";

    static final String FROM_JAVA_CHAT_MESSAGE = PYTHON_MODULE_PREFIX + "from_java_chat_message";

    static final String TO_JAVA_CHAT_MESSAGE = PYTHON_MODULE_PREFIX + "update_java_chat_message";

    static final String FROM_JAVA_DOCUMENT = PYTHON_MODULE_PREFIX + "from_java_document";

    static final String UPDATE_JAVA_DOCUMENT = PYTHON_MODULE_PREFIX + "update_java_document";

    static final String FROM_JAVA_VECTOR_STORE_QUERY =
            PYTHON_MODULE_PREFIX + "from_java_vector_store_query";

    static final String GET_PYTHON_TOOL_METADATA =
            PYTHON_MODULE_PREFIX + "get_python_tool_metadata";

    static final String INVOKE_PYTHON_TOOL = PYTHON_MODULE_PREFIX + "invoke_python_tool";

    private final PythonInterpreterManager interpreterManager;
    private final JavaResourceAdapter javaResourceAdapter;
    private PyObject pythonResourceCache;

    public PythonResourceAdapterImpl(
            PyObject pythonResourceCache,
            PythonInterpreterManager interpreterManager,
            JavaResourceAdapter javaResourceAdapter) {
        this.pythonResourceCache = pythonResourceCache;
        this.interpreterManager = interpreterManager;
        this.javaResourceAdapter = javaResourceAdapter;
    }

    @Override
    public void close() throws Exception {
        // Only release the handle. The Python cache owns the context and its resources.
        PyObject cacheHandle = pythonResourceCache;
        pythonResourceCache = null;
        if (cacheHandle != null) {
            cacheHandle.close();
        }
    }

    @Override
    public PyObject getResource(String resourceName, String resourceType) {
        // Cached handles must survive retirement of the worker that observes a cache miss.
        return (PyObject)
                interpreterManager.invokeOnOwner(
                        GET_RESOURCE, pythonResourceCache, resourceName, resourceType);
    }

    @Override
    public Object toPythonChatMessage(ChatMessage message) {
        return interpreterManager.invoke(FROM_JAVA_CHAT_MESSAGE, message);
    }

    @Override
    public ChatMessage fromPythonChatMessage(Object pythonChatMessage) {
        return ChatMessage.fromMap(
                (Map<String, Object>)
                        interpreterManager.invoke(TO_JAVA_CHAT_MESSAGE, pythonChatMessage));
    }

    @Override
    public ChatResult fromPythonChatResult(Object response) {
        return ChatResult.fromMap(
                (Map<String, Object>) interpreterManager.invoke(TO_JAVA_CHAT_MESSAGE, response));
    }

    @Override
    public Object toPythonDocuments(List<Document> documents) {
        List<Object> pythonDocuments = new ArrayList<>();
        for (Document document : documents) {
            pythonDocuments.add(interpreterManager.invoke(FROM_JAVA_DOCUMENT, document));
        }
        return pythonDocuments;
    }

    @Override
    public List<Document> fromPythonDocuments(List<PyObject> pythonDocuments) {
        List<Document> documents = new ArrayList<>();
        for (PyObject pythonDocument : pythonDocuments) {
            documents.add(
                    new Document(
                            pythonDocument.getAttr("content", String.class),
                            (Map<String, Object>) pythonDocument.getAttr("metadata", Map.class),
                            pythonDocument.getAttr("id", String.class),
                            null,
                            pythonDocument.getAttr("score", Float.class)));
        }
        return documents;
    }

    @Override
    public Object toPythonVectorStoreQuery(VectorStoreQuery query) {
        return interpreterManager.invoke(FROM_JAVA_VECTOR_STORE_QUERY, query);
    }

    @Override
    public VectorStoreQueryResult fromPythonVectorStoreQueryResult(
            PyObject pythonVectorStoreQueryResult) {
        try (PythonObjectScope scope = new PythonObjectScope()) {
            List<PyObject> pythonDocuments =
                    scope.own(
                            (List<PyObject>)
                                    pythonVectorStoreQueryResult.getAttr("documents", List.class));
            return new VectorStoreQueryResult(fromPythonDocuments(pythonDocuments));
        }
    }

    @Override
    public Object convertToPythonTool(Tool tool) {
        if (tool instanceof HookedTool) {
            Tool delegate = ((HookedTool) tool).getDelegate();
            if (delegate instanceof PythonMCPTool) {
                // Read metadata from the delegate but invoke the scoped tool with its hooks.
                return interpreterManager.invoke(
                        FROM_JAVA_TOOL,
                        tool,
                        javaResourceAdapter,
                        ((PythonMCPTool) delegate).getToolExecutionMetadata(new ToolParameters()));
            }
        }
        return interpreterManager.invoke(
                FROM_JAVA_TOOL,
                tool,
                JavaResourceAdapter.canInvokeTool(tool) ? javaResourceAdapter : null);
    }

    @Override
    public Object callMethod(Object obj, String methodName, Map<String, Object> kwargs) {
        return interpreterManager.invoke(CALL_METHOD, obj, methodName, kwargs);
    }

    @Override
    public void setMetricGroup(Object pythonResource, FlinkAgentsMetricGroup metricGroup) {
        interpreterManager.invoke(SET_METRIC_GROUP, pythonResource, metricGroup);
    }

    @Override
    public Object invoke(String name, Object... args) {
        return interpreterManager.invoke(name, args);
    }

    @Override
    public Map<String, String> getPythonToolMetadata(String module, String qualName) {
        return getPythonToolMetadata(module, qualName, java.util.List.of());
    }

    @Override
    public Map<String, String> getPythonToolMetadata(
            String module, String qualName, java.util.List<String> injectedArgs) {
        @SuppressWarnings("unchecked")
        Map<String, String> result =
                (Map<String, String>)
                        interpreterManager.invoke(
                                GET_PYTHON_TOOL_METADATA, module, qualName, injectedArgs);
        if (result == null) {
            throw new IllegalStateException(
                    "Python get_python_tool_metadata returned null for " + module + ":" + qualName);
        }
        return result;
    }

    @Override
    public Object invokePythonTool(
            String module,
            String qualName,
            Map<String, Object> kwargs,
            java.util.List<String> injectedArgs) {
        return interpreterManager.invoke(
                INVOKE_PYTHON_TOOL, module, qualName, kwargs, injectedArgs);
    }

    @Override
    public void validatePythonToolHook(String module, String qualName) {
        interpreterManager.invoke(
                PYTHON_MODULE_PREFIX + "validate_python_tool_hook", module, qualName);
    }

    @Override
    public ToolHookContext invokePythonToolHook(
            String module, String qualName, ToolHookContext context) {
        Map<String, Object> data =
                ToolHookContextCodec.encode(
                        context, ToolHookContextCodec.arguments(context.getRequest()));
        Map<String, Object> updated =
                (Map<String, Object>)
                        interpreterManager.invoke(
                                PYTHON_MODULE_PREFIX + "invoke_python_tool_hook",
                                module,
                                qualName,
                                data);
        if (context.getResult() == null) {
            context.replaceArguments(
                    new ToolParameters((Map<String, Object>) updated.get("kwargs")));
        }
        return ToolHookContextCodec.applyOutcome(context, updated);
    }
}
