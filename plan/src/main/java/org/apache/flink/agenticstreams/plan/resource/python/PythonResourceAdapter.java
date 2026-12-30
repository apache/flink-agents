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

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQueryResult;
import pemja.core.object.PyObject;

import javax.annotation.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Adapter interface for managing Python resources and facilitating Java-Python interoperability.
 * This interface provides methods to interact with Python objects, invoke Python methods, and
 * handle data conversion between Java and Python environments.
 */
public interface PythonResourceAdapter extends AutoCloseable {

    /**
     * Retrieves a Python resource by name and type.
     *
     * @param resourceName the name of the resource to retrieve
     * @param resourceType the type of the resource
     * @return the retrieved resource object
     */
    PyObject getResource(String resourceName, String resourceType);

    /** Borrow the tools or prompts already discovered by this scope's Python cache. */
    List<PyObject> getMcpResources(String serverName, ResourceType type);

    /**
     * Converts a Java ChatMessage object to its Python equivalent.
     *
     * @param message the Java ChatMessage to convert
     * @return the Python representation of the chat message
     */
    Object toPythonChatMessage(ChatMessage message);

    /**
     * Converts a Python chat message object back to a Java ChatMessage.
     *
     * @param pythonChatMessage the Python chat message object to convert
     * @return the Java ChatMessage representation
     */
    ChatMessage fromPythonChatMessage(Object pythonChatMessage);

    ChatResult fromPythonChatResult(Object pythonResponse);

    /**
     * Converts a list of java document object to its Python equivalent.
     *
     * @param documents the list of java document to convert
     * @return the Python representation of the documents
     */
    Object toPythonDocuments(List<Document> documents);

    /**
     * Converts List of Python Document object back to a list of Java Document.
     *
     * @param pythonDocuments the List of Python Document object to convert
     * @return the list of Java Document representation
     */
    List<Document> fromPythonDocuments(List<PyObject> pythonDocuments);

    /**
     * Converts a Java VectorStoreQuery object to its Python equivalent.
     *
     * @param query the Java VectorStoreQuery to convert
     * @return the Python representation of the vector store query
     */
    Object toPythonVectorStoreQuery(VectorStoreQuery query);

    /**
     * Converts a Python VectorStoreQuery object back to a Java VectorStoreQuery.
     *
     * @param pythonVectorStoreQueryResult the Python VectorStoreQuery object to convert
     * @return the Java VectorStoreQuery representation
     */
    VectorStoreQueryResult fromPythonVectorStoreQueryResult(PyObject pythonVectorStoreQueryResult);

    /**
     * Invokes a method on a Python object with the specified parameters.
     *
     * @param obj the Python object on which to call the method
     * @param methodName the name of the method to invoke
     * @param kwargs keyword arguments to pass to the method
     * @return the result of the method invocation
     */
    Object callMethod(Object obj, String methodName, Map<String, Object> kwargs);

    /**
     * Binds a Java metric group to a Python resource.
     *
     * @param pythonResource the Python resource object
     * @param metricGroup the Java metric group to expose through Python's metric group API
     */
    default void setMetricGroup(Object pythonResource, FlinkAgentsMetricGroup metricGroup) {}

    /**
     * Invokes a method with the specified name and arguments.
     *
     * @param name the name of the method to invoke
     * @param args the arguments to pass to the method
     * @return the result of the method invocation
     */
    Object invoke(String name, Object... args);

    /**
     * Look up tool metadata for a Python function across the JVM&rarr;Python bridge.
     *
     * <p>The Java side asks the Python side to introspect a callable identified by {@code module} +
     * {@code qualName}, and returns a flat {@code Map<String, String>} with keys {@code "name"},
     * {@code "description"}, {@code "inputSchema"} (a JSON schema string compatible with {@code
     * ToolMetadata.inputSchema}), and optional {@code "injectedArgs"} (a JSON object string
     * carrying callable-declared injected arguments).
     *
     * <p>The return shape is intentionally flat — pemja can SIGSEGV when returning arbitrary Python
     * objects to Java on non-main-interpreter threads.
     *
     * @param module the Python module containing the callable
     * @param qualName the qualified name of the callable inside the module (e.g. {@code "fn"} or
     *     {@code "MyClass.method"})
     * @return flat map with keys "name", "description", "inputSchema", and optional "injectedArgs"
     */
    Map<String, String> getPythonToolMetadata(String module, String qualName);

    /**
     * Look up Python function tool metadata while hiding framework-injected arguments from the
     * model-facing schema. The returned flat map may also include callable-declared injected
     * arguments under "injectedArgs" so the Java host can merge them before tool execution.
     */
    Map<String, String> getPythonToolMetadata(
            String module, String qualName, List<String> injectedArgs);

    /**
     * Invoke a Python callable as a tool, passing keyword arguments. Used when a Java chat model's
     * tool list contains a {@code plan.FunctionTool} whose function descriptor is a {@code
     * PythonFunction}: instead of routing the invocation through Java reflection, dispatch it
     * across the bridge so the underlying Python function runs in the Pemja interpreter.
     *
     * @param module the Python module containing the callable
     * @param qualName the qualified name of the callable inside the module
     * @param kwargs keyword arguments to pass to the callable; LLM tool calls always arrive as
     *     keyword arguments
     * @param injectedArgs names of the arguments that must not be mentioned to the model
     * @return the bridge-encoded tool result; implementations may return a raw value for backward
     *     compatibility
     */
    Object invokePythonTool(
            String module, String qualName, Map<String, Object> kwargs, List<String> injectedArgs);

    /** Prepare tools in the Python cache without exporting live Python objects. */
    default void prepareChatTools(PyObject setup, List<String> names) {
        throw new UnsupportedOperationException("Python chat tool preparation is unavailable");
    }

    /** Invoke a prepared setup with tool names resolved through this scope's Python cache. */
    default ChatResult chatWithToolNames(
            PyObject setup,
            List<ChatMessage> messages,
            List<String> names,
            Map<String, Object> params,
            @Nullable String schemaInstruction) {
        throw new UnsupportedOperationException("Python chat with selected tools is unavailable");
    }

    /** Resolve and validate a Python tool hook without invoking it. */
    default void validatePythonToolHook(String module, String qualName) {
        throw new UnsupportedOperationException("Python tool hook validation is unavailable");
    }

    /** Check a Python chat hook without calling the model or hook. */
    default void validatePythonChatHook(String module, String qualName) {
        throw new UnsupportedOperationException("Python chat hook validation is unavailable");
    }

    /** Apply a Python chat hook to the supplied context. */
    default ChatHookContext invokePythonChatHook(
            String module, String qualName, ChatHookContext context) {
        throw new UnsupportedOperationException("Python chat hook execution is unavailable");
    }

    /** Apply a Python tool hook to the encoded context and return the updated context. */
    default ToolHookContext invokePythonToolHook(
            String module, String qualName, ToolHookContext context) {
        throw new UnsupportedOperationException("Python tool hook execution is unavailable");
    }
}
