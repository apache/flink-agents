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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameterInjection;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.CollectionManageableVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.plan.chat.ChatToolResolver;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceWrapper;
import org.apache.flink.agenticstreams.plan.resource.python.PythonTool;
import org.apache.flink.agenticstreams.plan.resource.python.PythonToolResultConverter;
import org.apache.flink.agenticstreams.plan.tools.AsyncTool;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;
import org.apache.flink.agenticstreams.runtime.resource.MCPDiscoveryResult;
import org.apache.flink.agenticstreams.runtime.resource.ResourceContextImpl;
import org.apache.flink.agenticstreams.runtime.skill.SkillManager;

import javax.annotation.Nullable;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/** Adapter for managing Java resources and facilitating Python-Java interoperability. */
public class JavaResourceAdapter {
    private static final ObjectMapper DATA_BLOCK_MAPPER = new ObjectMapper();

    private final ResourceContext resourceContext;

    /**
     * Class loader used to resolve Java tool methods declared by name. Captured at construction
     * (the operator passes its {@code RuntimeContext.getUserCodeClassLoader()}) because pemja
     * worker threads inherit the JVM system loader as their context loader and would not see
     * user-supplied jars added via {@code env.add_jars(...)}.
     */
    private final transient ClassLoader userCodeClassLoader;

    private final Map<String, FunctionTool> functionTools = new ConcurrentHashMap<>();
    private final Map<Method, UnaryOperator<ChatHookContext>> chatHooks = new ConcurrentHashMap<>();
    private final Map<Method, UnaryOperator<ToolHookContext>> toolHooks = new ConcurrentHashMap<>();

    public JavaResourceAdapter(ResourceContext resourceContext, ClassLoader userCodeClassLoader) {
        this.resourceContext = resourceContext;
        this.userCodeClassLoader = userCodeClassLoader;
    }

    JavaResourceAdapter withResourceContext(ResourceContext resourceContext) {
        if (resourceContext == null || resourceContext == this.resourceContext) {
            return this;
        }
        return new JavaResourceAdapter(resourceContext, userCodeClassLoader);
    }

    /** Python borrows these directories until the owning resource scope closes. */
    public List<String> getMaterializedSkillSourceDirs() throws Exception {
        SkillManager manager = ((ResourceContextImpl) resourceContext).getSkillManager();
        if (manager == null) {
            throw new IllegalStateException("No skill configuration in the Java resource scope");
        }
        return manager.getMaterializedSourceDirs();
    }

    /**
     * Retrieves a Java resource by name and type value. This method is intended for use by the
     * Python interpreter.
     *
     * @param name the name of the resource to retrieve
     * @param typeValue the type value of the resource
     * @return the resource
     * @throws Exception if the resource cannot be retrieved
     */
    public Resource getResource(String name, String typeValue) throws Exception {
        return resourceContext.getResource(name, ResourceType.fromValue(typeValue));
    }

    /** Share the Java discovery result with the Python cache during scope initialization. */
    public MCPDiscoveryResult getMcpResources(String serverName) {
        return ((ResourceContextImpl) resourceContext).getMcpResources(serverName);
    }

    /** The Python cache applies the calling scope's hooks to the proxy itself. */
    public Tool getToolForPythonCache(String name) throws Exception {
        Tool tool = (Tool) resourceContext.getResource(name, ResourceType.TOOL);
        return tool instanceof HookedTool ? ((HookedTool) tool).getDelegate() : tool;
    }

    /** Whether the Java store supports creating and deleting collections. */
    public boolean supportsCollectionManagement(BaseVectorStore store) {
        return store instanceof CollectionManageableVectorStore;
    }

    /** Reuse the store's bound model, unwrapping a Python model for its original interpreter. */
    public @Nullable Object getVectorStoreEmbeddingModel(BaseVectorStore store) {
        BaseEmbeddingModelSetup model = store.getEmbeddingModel();
        return model instanceof PythonResourceWrapper
                ? ((PythonResourceWrapper) model).getPythonResource()
                : model;
    }

    /** Async tools require a RunnerContext. PythonTool carries metadata only. */
    public static boolean canInvokeTool(Tool tool) {
        return !(tool instanceof AsyncTool || tool instanceof PythonTool);
    }

    /** Tool metadata for Python models bound to Java-owned subagents. Execution stays in Java. */
    public String getSubagentToolMetadata(String name) throws Exception {
        return DATA_BLOCK_MAPPER.writeValueAsString(
                resourceContext.getSubagentTool(name).getMetadata());
    }

    /**
     * Convert a Python chat message to a Java chat message. This method is intended for use by the
     * Python interpreter.
     *
     * <p>The Python caller extracts the message fields before crossing into Java. Keeping this
     * method Java-only avoids an unnecessary Python→Java→Python callback while constructing the
     * Java value.
     *
     * @param message the canonical message map extracted in Python
     * @return the Java chat message
     */
    public ChatMessage fromPythonChatMessage(Map<String, Object> message) {
        return ChatMessage.fromMap(message);
    }

    /** Bind model-facing definitions without resolving or invoking Python resources. */
    public ChatResult chatWithPythonTools(
            BaseChatModelConnection connection,
            List<ChatMessage> messages,
            List<Map<String, Object>> metadata,
            Map<String, Object> modelParams)
            throws IOException {
        List<Tool> tools = new ArrayList<>(metadata.size());
        for (Map<String, Object> item : metadata) {
            tools.add(new PythonTool(DATA_BLOCK_MAPPER.valueToTree(item)));
        }
        return connection.chat(messages, tools, modelParams);
    }

    /** Restore a data block from its canonical Python map. */
    public DataContentBlock fromPythonDataContentBlock(Map<String, Object> block) {
        return DATA_BLOCK_MAPPER.convertValue(block, DataContentBlock.class);
    }

    /** Rebuild a setup request from Python without transferring tool or schema objects. */
    public ChatResult chat(
            BaseChatModelSetup model,
            List<ChatMessage> messages,
            @Nullable Map<String, Object> promptArgs,
            Map<String, Object> modelParams,
            boolean bindTools,
            @Nullable String schemaInstruction) {
        return model.chat(
                ChatRequest.builder()
                        .messages(messages)
                        .promptArgs(promptArgs)
                        .modelParams(modelParams)
                        .tools(bindTools ? null : List.of())
                        .schemaInstruction(schemaInstruction)
                        .build());
    }

    /** Open the selected tools in the caller's Java scope before dispatching async chat. */
    public void prepareChatTools(BaseChatModelSetup model, List<String> names) throws Exception {
        ChatToolResolver.resolve(model, names, resourceContext);
    }

    /** Apply a Python action's prepared request using Java-owned tools. */
    public ChatResult chatWithToolNames(
            BaseChatModelSetup model,
            List<ChatMessage> messages,
            List<String> names,
            Map<String, Object> params,
            @Nullable String schemaInstruction)
            throws Exception {
        return model.chat(
                ChatRequest.builder()
                        .messages(
                                model.injectSystemInstructions(
                                        messages,
                                        schemaInstruction,
                                        names.contains(Skills.LOAD_SKILL_TOOL)))
                        .promptArgs(null)
                        .tools(ChatToolResolver.resolve(model, names, resourceContext))
                        .modelParams(params)
                        .build());
    }

    /** Restore a batch of data blocks in one call from Python, preserving input order. */
    public List<DataContentBlock> fromPythonDataContentBlocks(List<Map<String, Object>> blocks) {
        List<DataContentBlock> result = new ArrayList<>(blocks.size());
        for (Map<String, Object> block : blocks) {
            result.add(fromPythonDataContentBlock(block));
        }
        return result;
    }

    public ChatResult fromPythonChatResult(Map<String, Object> response) {
        return ChatResult.fromMap(response);
    }

    /**
     * Build a Java {@link Document} from already-extracted Python fields. The earlier overload
     * accepted a {@code PyObject} and called {@code getAttr} from Java, which crashes the JVM when
     * Python invokes the bridge from a thread mem0 (or any other consumer) span up itself: the
     * reverse Java→Python attribute lookup is unsafe outside Pemja's main interpreter thread state.
     * Pulling the fields out on the Python side (where the GIL is already held by the calling
     * thread) sidesteps that altogether.
     */
    public Document fromPythonDocument(
            String content,
            Map<String, Object> metadata,
            String id,
            float[] embedding,
            Float score) {
        return new Document(content, metadata, id, embedding, score);
    }

    /**
     * Resolve the metadata for a Java static tool method declared by fully-qualified class name,
     * method name and parameter type names.
     *
     * <p>Invoked from the Python side via the {@code _j_resource_adapter} bridge when a {@code
     * plan.FunctionTool} backed by a {@code JavaFunction} first materialises its metadata. Reuses
     * the compiled {@link FunctionTool} once the {@code Method} is resolved, then flattens its
     * {@link ToolMetadata} plus any method-declared injected arguments into a {@code Map<String,
     * String>} before returning.
     *
     * <p>The flattening is required because pemja can crash with a SIGSEGV inside {@code
     * JcpPyJObject_New} when Java returns an arbitrary Java object to a Python call that originated
     * on a non-main interpreter thread (e.g. a Flink mailbox worker that resolves a tool's
     * metadata). Returning only String fields — which pemja maps natively to {@code str} —
     * sidesteps the reverse Java→Python object wrap entirely. The Python side rebuilds {@link
     * ToolMetadata} and injected-argument declarations from the flat map.
     */
    public Map<String, String> getJavaToolMetadata(
            String className, String methodName, List<String> parameterTypes) throws Exception {
        return getJavaToolMetadata(className, methodName, parameterTypes, List.of());
    }

    public Map<String, String> getJavaToolMetadata(
            String className,
            String methodName,
            List<String> parameterTypes,
            List<String> injectedArgs)
            throws Exception {
        Method method = resolveMethod(className, methodName, parameterTypes);
        ToolMetadata metadata = functionTool(method, injectedArgs).getMetadata();
        Map<String, ToolParameterInjection> annotatedInjectedArgs =
                FunctionTool.getInjectedArgs(method);
        Map<String, String> result = PythonTool.toPythonMetadata(metadata);
        result.put("injectedArgs", new ObjectMapper().writeValueAsString(annotatedInjectedArgs));
        return result;
    }

    /**
     * Invoke a Java static tool method with keyword arguments coming from a Python tool call.
     *
     * <p>Arguments include the framework-resolved injection values. The owning Java function tool
     * validates and binds arguments before invocation, using the complete function signature. The
     * response uses an internal envelope to preserve explicit tool failures across the bridge.
     * {@code injectedArgs} names the arguments that must not be mentioned to the model.
     */
    public Map<String, Object> invokeJavaTool(
            String className,
            String methodName,
            List<String> parameterTypes,
            Map<String, Object> arguments,
            List<String> injectedArgs)
            throws Exception {
        Method method = resolveMethod(className, methodName, parameterTypes);
        return invokeToolInstance(functionTool(method, injectedArgs), arguments);
    }

    /** Invoke an already resolved tool in its original scope without another resource lookup. */
    public Map<String, Object> invokeToolInstance(Tool tool, Map<String, Object> arguments) {
        return toolResponseToMap(tool.call(new ToolParameters(arguments)));
    }

    /**
     * Format a prompt the caller already holds and return flat message maps.
     *
     * <p>Backs {@code JavaPrompt.format_messages} in Python. The Python side cannot run {@code
     * formatMessages} itself: building the argument needs a {@code MessageRole} handle, and {@code
     * pemja.findClass} resolves class names through the JVM system class loader, which does not see
     * the classes on the job's user-code class loader. The role therefore crosses as its wire value
     * and is resolved here.
     *
     * <p>The prompt arrives as the instance the wrapper was built around, so formatting neither
     * looks the prompt up again nor needs the name it was registered under.
     *
     * <p>Results are flattened to maps because a call originating on a non-main interpreter thread
     * must not hand back Java objects.
     *
     * @param prompt the Java prompt the caller holds
     * @param roleValue the wire value of the role applied to text templates, such as {@code user}
     * @param variables the template variables
     * @return the formatted messages encoded for the Python bridge
     */
    public List<Map<String, Object>> formatPromptMessages(
            Prompt prompt, String roleValue, Map<String, String> variables) {
        return prompt
                .formatMessages(
                        MessageRole.fromValue(roleValue), variables == null ? Map.of() : variables)
                .stream()
                .map(ChatMessage::toMap)
                .collect(Collectors.toList());
    }

    /**
     * Flatten the metadata of a Java tool instance the caller already holds.
     *
     * <p>Backs {@code JavaMCPServer} in Python, which wraps the tool instances the Java server
     * advertises. The fields cross as strings, because a call originating on a non-main interpreter
     * thread must not hand back Java objects.
     *
     * @param tool the Java tool the caller holds
     * @return the tool name, description, and input schema
     */
    public Map<String, String> getToolMetadata(Tool tool) {
        return PythonTool.toPythonMetadata(tool.getMetadata());
    }

    /** Encode a tool response so pemja only receives strings, booleans, lists, and maps. */
    static Map<String, Object> toolResponseToMap(ToolResponse response) {
        Map<String, Object> result = new HashMap<>();
        result.put(PythonToolResultConverter.RESULT_MARKER, "response");
        result.put("metadata", response.getMetadata());
        result.put("error", response.getError());
        result.put("blocks", DATA_BLOCK_MAPPER.convertValue(response.getBlocks(), List.class));
        return result;
    }

    public Map<String, Object> invokeJavaChatHook(
            String clazz, String method, List<String> types, Map<String, Object> data)
            throws Exception {
        Method resolved = resolveMethod(clazz, method, types);
        UnaryOperator<ChatHookContext> hook =
                chatHooks.computeIfAbsent(resolved, m -> Hook.fromMethod(m).forChat());
        ChatHookChain.Context context = ChatHookContextCodec.decode(data);
        if (hook.apply(context) != context) {
            throw new IllegalArgumentException("A chat hook must return the supplied context");
        }
        return ChatHookContextCodec.encodeChanges(context, data.get("result") != null);
    }

    public Map<String, Object> invokeJavaToolHook(
            String clazz, String method, List<String> types, Map<String, Object> context)
            throws Exception {
        Method resolved = resolveMethod(clazz, method, types);
        UnaryOperator<ToolHookContext> hook =
                toolHooks.computeIfAbsent(resolved, m -> Hook.fromMethod(m).forTool());
        ToolHookContext ctx = ToolHookContextCodec.decode(context);
        boolean post = ctx.getResult() != null;
        if (post) {
            ctx = new HookedTool.Context(HookedTool.copyRequest(ctx.getRequest()), ctx.getResult());
        }
        ToolHookContext next = hook.apply(ctx);
        HookedTool.validateOutput(ctx, next);
        return ToolHookContextCodec.encode(
                next,
                post
                        ? (Map<String, Object>) context.get("kwargs")
                        : ToolHookContextCodec.arguments(next.getRequest()));
    }

    /** Invoke a Java static action method with positional arguments from Python. */
    public Object invokeJavaAction(
            String className,
            String methodName,
            List<String> parameterTypes,
            List<Object> arguments)
            throws Exception {
        Method method = resolveMethod(className, methodName, parameterTypes);
        if (!Modifier.isStatic(method.getModifiers())) {
            throw new IllegalArgumentException(
                    "JavaAction target must be a static method. Got instance method: "
                            + className
                            + "#"
                            + methodName);
        }
        Object[] args = arguments == null ? new Object[0] : arguments.toArray();
        return method.invoke(null, args);
    }

    private FunctionTool functionTool(Method method, List<String> injectedNames) {
        List<String> sortedNames = new ArrayList<>(injectedNames);
        java.util.Collections.sort(sortedNames);
        String key = method.toGenericString() + sortedNames;
        return functionTools.computeIfAbsent(
                key,
                ignored -> {
                    Map<String, ToolParameterInjection> declarations =
                            new HashMap<>(FunctionTool.getInjectedArgs(method));
                    for (String name : injectedNames) {
                        declarations.putIfAbsent(
                                name, ToolParameterInjection.fromSensoryMemory(name));
                    }
                    try {
                        return FunctionTool.forResource(
                                method.getName(),
                                new org.apache.flink.agenticstreams.plan.JavaFunction(
                                        method.getDeclaringClass(),
                                        method.getName(),
                                        method.getParameterTypes()),
                                declarations);
                    } catch (Exception error) {
                        throw new IllegalArgumentException("Cannot resolve function tool", error);
                    }
                });
    }

    private Method resolveMethod(String className, String methodName, List<String> parameterTypes)
            throws ClassNotFoundException, NoSuchMethodException {
        ClassLoader classLoader =
                userCodeClassLoader != null
                        ? userCodeClassLoader
                        : Thread.currentThread().getContextClassLoader();
        Class<?> clazz = Class.forName(className, true, classLoader);
        Class<?>[] paramClasses = new Class<?>[parameterTypes.size()];
        for (int i = 0; i < parameterTypes.size(); i++) {
            paramClasses[i] = resolveType(parameterTypes.get(i), classLoader);
        }
        return clazz.getMethod(methodName, paramClasses);
    }

    private static Class<?> resolveType(String typeName, ClassLoader classLoader)
            throws ClassNotFoundException {
        switch (typeName) {
            case "boolean":
                return boolean.class;
            case "byte":
                return byte.class;
            case "short":
                return short.class;
            case "int":
                return int.class;
            case "long":
                return long.class;
            case "float":
                return float.class;
            case "double":
                return double.class;
            case "char":
                return char.class;
            case "void":
                return void.class;
            default:
                return Class.forName(typeName, true, classLoader);
        }
    }
}
