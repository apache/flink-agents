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
package org.apache.flink.agents.runtime.python.utils;

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.vectorstores.Document;
import org.apache.flink.agents.api.vectorstores.VectorStoreQuery;
import org.apache.flink.agents.api.vectorstores.VectorStoreQueryResult;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonMCPTool;
import org.apache.flink.agents.plan.resource.python.PythonObjectScope;
import org.apache.flink.agents.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agents.plan.resource.python.PythonResourceWrapper;
import org.apache.flink.agents.plan.resource.python.PythonTool;
import org.apache.flink.agents.plan.tools.AsyncTool;
import org.apache.flink.agents.plan.tools.HookedTool;
import org.apache.flink.util.ExceptionUtils;
import pemja.core.object.PyObject;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

public class PythonResourceAdapterImpl implements PythonResourceAdapter, AutoCloseable {

    static final String JAVA_RESOURCE = "j_resource";

    static final String JAVA_RESOURCE_ADAPTER = "j_resource_adapter";

    static final String RESOURCE_CONTEXT_KEY = "resource_context";

    static final String PYTHON_MODULE_PREFIX = "python_java_utils.";

    static final String GET_RESOURCE_CONTEXT = PYTHON_MODULE_PREFIX + "get_resource_context";

    static final String CALL_METHOD = PYTHON_MODULE_PREFIX + "call_method";

    static final String SET_METRIC_GROUP = PYTHON_MODULE_PREFIX + "set_metric_group";

    static final String CREATE_RESOURCE = PYTHON_MODULE_PREFIX + "create_resource";

    static final String FROM_JAVA_RESOURCE = PYTHON_MODULE_PREFIX + "from_java_resource";

    static final String FROM_JAVA_TOOL = PYTHON_MODULE_PREFIX + "from_java_tool";

    static final String FROM_JAVA_PROMPT = PYTHON_MODULE_PREFIX + "from_java_prompt";

    static final String FROM_JAVA_CHAT_MESSAGE = PYTHON_MODULE_PREFIX + "from_java_chat_message";

    static final String TO_JAVA_CHAT_MESSAGE = PYTHON_MODULE_PREFIX + "update_java_chat_message";

    static final String FROM_JAVA_DOCUMENT = PYTHON_MODULE_PREFIX + "from_java_document";

    static final String UPDATE_JAVA_DOCUMENT = PYTHON_MODULE_PREFIX + "update_java_document";

    static final String FROM_JAVA_VECTOR_STORE_QUERY =
            PYTHON_MODULE_PREFIX + "from_java_vector_store_query";

    static final String GET_PYTHON_TOOL_METADATA =
            PYTHON_MODULE_PREFIX + "get_python_tool_metadata";

    static final String INVOKE_PYTHON_TOOL = PYTHON_MODULE_PREFIX + "invoke_python_tool";

    private final ResourceContext resourceContext;
    private final PythonInterpreterManager interpreterManager;
    private final JavaResourceAdapter javaResourceAdapter;
    private final Map<ResourceContext, PythonResourceAdapterImpl> scopedAdapters =
            new ConcurrentHashMap<>();
    private PyObject pythonResourceContext;

    public PythonResourceAdapterImpl(
            ResourceContext resourceContext,
            PythonInterpreterManager interpreterManager,
            JavaResourceAdapter javaResourceAdapter) {
        this.resourceContext = resourceContext;
        this.interpreterManager = interpreterManager;
        this.javaResourceAdapter = javaResourceAdapter;
    }

    public void open() {
        pythonResourceContext = (PyObject) interpreterManager.invoke(GET_RESOURCE_CONTEXT, this);
    }

    private void openOnOwner() {
        pythonResourceContext =
                (PyObject) interpreterManager.invokeOnOwner(GET_RESOURCE_CONTEXT, this);
    }

    @Override
    public void close() throws Exception {
        Throwable firstFailure = null;
        for (PythonResourceAdapterImpl scoped : scopedAdapters.values()) {
            try {
                scoped.close();
            } catch (Throwable t) {
                firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
            }
        }
        scopedAdapters.clear();
        // Clear first because Pemja's close performs an unguarded native decRef.
        PyObject resourceContext = pythonResourceContext;
        pythonResourceContext = null;
        if (resourceContext != null) {
            try {
                resourceContext.close();
            } catch (Throwable t) {
                firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
            }
        }
        if (firstFailure != null) {
            ExceptionUtils.rethrowException(firstFailure);
        }
    }

    @Override
    public void validatePythonChatHook(String module, String qualName) {
        interpreterManager.invoke(
                PYTHON_MODULE_PREFIX + "validate_python_chat_hook", module, qualName);
    }

    @Override
    public ChatHookContext invokePythonChatHook(
            String module, String qualName, ChatHookContext context) {
        Map<String, Object> data =
                (Map<String, Object>)
                        interpreterManager.invoke(
                                PYTHON_MODULE_PREFIX + "invoke_python_chat_hook",
                                module,
                                qualName,
                                ChatHookContextCodec.encode(context));
        if (data.containsKey("cancelled")) {
            throw new CancellationException((String) data.get("cancelled"));
        }
        HookedChatModelSetup.Context updated = ChatHookContextCodec.decode(data);
        if (context.getResult() == null) {
            context.replaceArguments(updated.getRequest().getArguments());
        }
        String rejection = updated.getRejection();
        if (rejection != null) {
            return context.rejectChatCall(rejection);
        }
        return updated.getResult() == null ? context : context.setResult(updated.getResult());
    }

    public Object getResource(String resourceName, String resourceType) {
        Resource resource;
        try {
            resource =
                    this.resourceContext.getResource(
                            resourceName, ResourceType.fromValue(resourceType));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        if (resource instanceof PythonResourceWrapper) {
            PythonResourceWrapper pythonResource = (PythonResourceWrapper) resource;
            return pythonResource.getPythonResource();
        }
        if (resource instanceof Tool) {
            return convertToPythonTool((Tool) resource);
        }
        if (resource instanceof Prompt) {
            return convertToPythonPrompt((Prompt) resource);
        }
        return toPythonResource(resourceType, resource);
    }

    private Object toPythonResource(String resourceType, Resource resource) {
        Map<String, Object> kwargs = new HashMap<>();
        kwargs.put(JAVA_RESOURCE, resource);
        kwargs.put(JAVA_RESOURCE_ADAPTER, javaResourceAdapter);
        kwargs.put(RESOURCE_CONTEXT_KEY, pythonResourceContext);
        return interpreterManager.invoke(FROM_JAVA_RESOURCE, resourceType, kwargs);
    }

    public List<String> resolveSkillNamesForSources(List<Map<String, Object>> sources)
            throws Exception {
        return javaResourceAdapter.resolveSkillNamesForSources(sources);
    }

    /** Build the {@code <available_skills>} discovery prompt for the given skill names. */
    public String generateAvailableSkillsPrompt(List<String> skillNames) throws Exception {
        return javaResourceAdapter.generateAvailableSkillsPrompt(skillNames);
    }

    /** Return the absolute directory paths backing the given skill names. */
    public List<String> getSkillDirs(List<String> skillNames) throws Exception {
        return javaResourceAdapter.getSkillDirs(skillNames);
    }

    @Override
    public PyObject initPythonResource(String module, String clazz, Map<String, Object> kwargs) {
        kwargs.put(RESOURCE_CONTEXT_KEY, pythonResourceContext);
        // Resource wrappers live in the operator-level cache and may outlive the managed worker
        // that observes the cache miss. Bind their root handles to the owner interpreter instead of
        // that worker's disposable interpreter.
        return (PyObject) interpreterManager.invokeOnOwner(CREATE_RESOURCE, module, clazz, kwargs);
    }

    @Override
    public PyObject initPythonResource(
            String module,
            String clazz,
            Map<String, Object> kwargs,
            @Nullable ResourceContext targetResourceContext) {
        if (targetResourceContext == null || targetResourceContext == this.resourceContext) {
            return initPythonResource(module, clazz, kwargs);
        }
        PythonResourceAdapterImpl scoped =
                scopedAdapters.computeIfAbsent(
                        targetResourceContext,
                        ctx -> {
                            JavaResourceAdapter scopedJavaAdapter =
                                    javaResourceAdapter != null
                                            ? javaResourceAdapter.withResourceContext(ctx)
                                            : null;
                            PythonResourceAdapterImpl child =
                                    new PythonResourceAdapterImpl(
                                            ctx, interpreterManager, scopedJavaAdapter);
                            child.openOnOwner();
                            return child;
                        });
        return scoped.initPythonResource(module, clazz, kwargs);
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
        // Async tools require a RunnerContext. Custom Python tools only carry metadata here.
        boolean metadataOnly = tool instanceof AsyncTool || tool instanceof PythonTool;
        return interpreterManager.invoke(
                FROM_JAVA_TOOL, tool, metadataOnly ? null : javaResourceAdapter);
    }

    /**
     * Wrap a Java prompt for Python, carrying the bridge it formats through.
     *
     * <p>A Python caller cannot run {@code formatMessages} on the Java instance: building the
     * argument needs a {@code MessageRole} handle, and {@code pemja.findClass} resolves class names
     * through the JVM system class loader, which does not see a job's user-code class loader. The
     * wrapper therefore holds this prompt and formats it through {@link
     * JavaResourceAdapter#formatPromptMessages}, which receives that same instance.
     */
    private Object convertToPythonPrompt(Prompt prompt) {
        return interpreterManager.invoke(FROM_JAVA_PROMPT, prompt, javaResourceAdapter);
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
    public Object invokePythonTool(String module, String qualName, Map<String, Object> kwargs) {
        return interpreterManager.invoke(INVOKE_PYTHON_TOOL, module, qualName, kwargs);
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
