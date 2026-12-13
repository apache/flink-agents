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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameterInjection;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.vectorstores.BaseVectorStore;
import org.apache.flink.agents.api.vectorstores.Document;
import org.apache.flink.agents.plan.resource.python.PythonResourceWrapper;
import org.apache.flink.agents.plan.tools.FunctionTool;
import org.apache.flink.agents.runtime.skill.repository.ClasspathSkillMaterializer;
import org.apache.flink.agents.runtime.skill.repository.SkillMaterializer;

import javax.annotation.Nullable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Adapter for managing Java resources and facilitating Python-Java interoperability. */
public class JavaResourceAdapter {
    private static final String TOOL_RESULT_MARKER = "__flink_agents_tool_result__";
    private static final ObjectMapper DATA_BLOCK_MAPPER = new ObjectMapper();

    private final ResourceContext resourceContext;

    /**
     * Class loader used to resolve Java tool methods declared by name. Captured at construction
     * (the operator passes its {@code RuntimeContext.getUserCodeClassLoader()}) because pemja
     * worker threads inherit the JVM system loader as their context loader and would not see
     * user-supplied jars added via {@code env.add_jars(...)}.
     */
    private final transient ClassLoader userCodeClassLoader;

    private final Map<String, FunctionTool> functionTools =
            new java.util.concurrent.ConcurrentHashMap<>();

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

    /** Materialize JAR resources for a Python-owned repository using the job's class loader. */
    public void extractClasspathSkills(
            String resource,
            String targetDirectory,
            long maxDownloadBytes,
            long maxExtractEntryBytes,
            long maxExtractTotalBytes,
            int maxExtractEntries)
            throws java.io.IOException {
        ClasspathSkillMaterializer.materializeInto(
                resource,
                userCodeClassLoader,
                java.nio.file.Path.of(targetDirectory),
                new SkillMaterializer.Limits(
                        maxDownloadBytes,
                        maxExtractEntryBytes,
                        maxExtractTotalBytes,
                        maxExtractEntries));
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

    /** Reuse the store's bound model, unwrapping a Python model for its original interpreter. */
    public @Nullable Object getVectorStoreEmbeddingModel(BaseVectorStore store) {
        BaseEmbeddingModelSetup model = store.getEmbeddingModel();
        return model instanceof PythonResourceWrapper
                ? ((PythonResourceWrapper) model).getPythonResource()
                : model;
    }

    /**
     * Generate the available skills prompt for the given skill names. Used by the Python {@code
     * JavaResourceContextWrapper} when a Python chat model running in a Java agent needs the skill
     * discovery prompt.
     */
    public String generateAvailableSkillsPrompt(List<String> skillNames) throws Exception {
        return resourceContext.generateAvailableSkillsPrompt(skillNames);
    }

    /** Tool metadata for Python models bound to Java-owned subagents. Execution stays in Java. */
    public String getSubagentToolMetadata(String name) throws Exception {
        return DATA_BLOCK_MAPPER.writeValueAsString(
                resourceContext.getSubagentTool(name).getMetadata());
    }

    /** Return absolute directory paths for the given skill names. */
    public List<String> getSkillDirs(List<String> skillNames) throws Exception {
        return resourceContext.getSkillDirs(skillNames);
    }

    /**
     * Resolve the skill names declared by a set of skill source specs. Used by the Python {@code
     * JavaResourceContextWrapper} when a Python chat model running in a Java agent was constructed
     * with a {@code Skills} object: the descriptor carries its sources as a marker, and expanding
     * that marker into names requires the agent's skill manager, which only the Java side owns.
     *
     * <p>The specs cross the boundary as plain {@code {"scheme": ..., "params": {...}}} maps, per
     * the bridge rule that values crossing into Java stay flattened to primitives, strings, lists,
     * and maps.
     *
     * @param sources the source specs as flat maps
     * @return the resolved skill names
     */
    public List<String> resolveSkillNamesForSources(List<Map<String, Object>> sources)
            throws Exception {
        List<SkillSourceSpec> specs = new java.util.ArrayList<>();
        if (sources != null) {
            ObjectMapper mapper = new ObjectMapper();
            for (Map<String, Object> source : sources) {
                specs.add(mapper.convertValue(source, SkillSourceSpec.class));
            }
        }
        return resourceContext.resolveSkillNamesForSources(specs);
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

    /** Restore a data block from its canonical Python map. */
    public DataContentBlock fromPythonDataContentBlock(Map<String, Object> block) {
        return DATA_BLOCK_MAPPER.convertValue(block, DataContentBlock.class);
    }

    /**
     * Forwards a prepared request without a native schema. Pemja cannot match the model's
     * four-argument overload when Python passes None for its Object schema parameter.
     */
    public ChatResult chatWithExplicitTools(
            BaseChatModelSetup model,
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams) {
        return model.chat(messages, tools, modelParams, null);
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
        Map<String, String> result = new HashMap<>();
        result.put("name", metadata.getName());
        result.put("description", metadata.getDescription());
        result.put("inputSchema", metadata.getInputSchema());
        result.put("injectedArgs", new ObjectMapper().writeValueAsString(annotatedInjectedArgs));
        return result;
    }

    /**
     * Invoke a Java static tool method with keyword arguments coming from a Python tool call.
     *
     * <p>Arguments include the framework-resolved injection values. The owning Java function tool
     * validates and binds arguments before invocation, using the complete function signature. The
     * response uses an internal envelope to preserve explicit tool failures across the bridge.
     */
    public Map<String, Object> invokeJavaTool(
            String className,
            String methodName,
            List<String> parameterTypes,
            Map<String, Object> arguments)
            throws Exception {
        Method method = resolveMethod(className, methodName, parameterTypes);
        return invokeToolInstance(functionTool(method, List.of()), arguments);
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
     * List the tools a Java MCP server advertises, flattened for the Python bridge.
     *
     * <p>Backs {@code JavaMCPServer.list_tools} in Python. The Python runtime registers one wrapper
     * per advertised tool, so a Python action or chat model resolves a Java MCP tool through the
     * ordinary resource lookup instead of a Java-only fallback on every miss.
     *
     * <p>Only metadata crosses, because a call originating on a non-main interpreter thread must
     * not hand back Java objects. The wrapper needs nothing else: it executes through {@link
     * #invokeResourceTool(String, String, Map)}, which resolves the tool by resource name.
     *
     * <p>The listing entry point is invoked reflectively: MCP classes are only built for Java 17+
     * and live in a module this one must not depend on, so {@code JavaMCPResourceDiscovery} reaches
     * them the same way.
     *
     * @param serverName the AgentPlan resource name of the MCP server
     * @return one map per advertised tool, holding its name, description, and input schema
     */
    public List<Map<String, Object>> listMCPServerTools(String serverName) throws Exception {
        List<Map<String, Object>> listed = new ArrayList<>();
        for (Object advertised : listMCPServerResources(serverName, "listTools")) {
            ToolMetadata metadata = ((Tool) advertised).getMetadata();
            Map<String, Object> entry = new HashMap<>();
            entry.put("name", metadata.getName());
            entry.put("description", metadata.getDescription());
            entry.put("input_schema", metadata.getInputSchema());
            listed.add(entry);
        }
        return listed;
    }

    /**
     * List the prompts a Java MCP server advertises, flattened for the Python bridge.
     *
     * <p>Backs {@code JavaMCPServer.list_prompts} in Python, which pairs every entry with the
     * prompt instance the Java resource context holds, so formatting stays in Java.
     *
     * @param serverName the AgentPlan resource name of the MCP server
     * @return one map per advertised prompt, holding its name and description
     */
    public List<Map<String, Object>> listMCPServerPrompts(String serverName) throws Exception {
        List<Map<String, Object>> listed = new ArrayList<>();
        for (Object advertised : listMCPServerResources(serverName, "listPrompts")) {
            Map<String, Object> entry = new HashMap<>();
            entry.put("name", readString(advertised, "getName"));
            entry.put("description", readString(advertised, "getDescription"));
            listed.add(entry);
        }
        return listed;
    }

    /** Invoke a listing entry point of a Java MCP server and return what it advertised. */
    private Iterable<?> listMCPServerResources(String serverName, String methodName)
            throws Exception {
        Resource server = resourceContext.getResource(serverName, ResourceType.MCP_SERVER);
        return (Iterable<?>) invokeOn(server, methodName);
    }

    /** Read an accessor the MCP classes declare outside the api module. */
    private static String readString(Object target, String methodName) throws Exception {
        return (String) invokeOn(target, methodName);
    }

    /**
     * Invoke a no-argument method on an MCP class and surface what the callee threw.
     *
     * <p>Unwrapping matters for both callers: a server-side failure must reach Python as its own
     * exception, because discovery reports an unreachable server by wrapping whatever it caught.
     */
    private static Object invokeOn(Object target, String methodName) throws Exception {
        Method method = target.getClass().getMethod(methodName);
        try {
            return method.invoke(target);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }

    /**
     * Invoke a Java tool by its AgentPlan resource name and return the bridge envelope.
     *
     * <p>Used by the Python runtime when a tool call resolved through {@link #getResource(String,
     * String)} is owned by the Java resource cache, such as a tool discovered from a Java MCP
     * server. The Python side then only holds a metadata-carrying wrapper, so the call itself has
     * to run here against the Java instance.
     *
     * @param name the AgentPlan resource name of the tool
     * @param typeValue the resource type value, expected to resolve to a tool
     * @param arguments the tool arguments
     * @return the tool response encoded for the Python bridge
     */
    public Map<String, Object> invokeResourceTool(
            String name, String typeValue, Map<String, Object> arguments) throws Exception {
        Resource resource = resourceContext.getResource(name, ResourceType.fromValue(typeValue));
        if (!(resource instanceof Tool)) {
            throw new IllegalArgumentException(
                    "Resource '"
                            + name
                            + "' of type "
                            + typeValue
                            + " is not a tool and cannot be invoked.");
        }
        ToolParameters parameters = new ToolParameters(arguments == null ? Map.of() : arguments);
        return toolResponseToMap(((Tool) resource).call(parameters));
    }

    /** Encode a tool response so pemja only receives strings, booleans, lists, and maps. */
    private Map<String, Object> toolResponseToMap(ToolResponse response) {
        Map<String, Object> result = new HashMap<>();
        result.put(TOOL_RESULT_MARKER, "response");
        result.put("metadata", response.getMetadata());
        result.put("success", response.isSuccess());
        result.put("error", response.getError());
        result.put("execution_time_ms", response.getExecutionTimeMs());
        result.put("tool_name", response.getToolName());
        result.put("blocks", new ObjectMapper().convertValue(response.getBlocks(), List.class));
        return result;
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
        List<String> sortedNames = new java.util.ArrayList<>(injectedNames);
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
                                new org.apache.flink.agents.plan.JavaFunction(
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
