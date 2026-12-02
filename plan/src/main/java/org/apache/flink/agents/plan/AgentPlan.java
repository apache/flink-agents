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

package org.apache.flink.agents.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.ChatModelConnection;
import org.apache.flink.agents.api.annotation.ChatModelSetup;
import org.apache.flink.agents.api.annotation.DecisionModelConnection;
import org.apache.flink.agents.api.annotation.DecisionModelSetup;
import org.apache.flink.agents.api.annotation.EmbeddingModelConnection;
import org.apache.flink.agents.api.annotation.EmbeddingModelSetup;
import org.apache.flink.agents.api.annotation.MCPServer;
import org.apache.flink.agents.api.annotation.MediaModelConnection;
import org.apache.flink.agents.api.annotation.MediaModelSetup;
import org.apache.flink.agents.api.annotation.Prompt;
import org.apache.flink.agents.api.annotation.RerankModel;
import org.apache.flink.agents.api.annotation.Tool;
import org.apache.flink.agents.api.annotation.VectorStore;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.chat.model.routing.CustomRoutingExecutor;
import org.apache.flink.agents.api.chat.model.routing.Escalation;
import org.apache.flink.agents.api.chat.model.routing.ModelRouter;
import org.apache.flink.agents.api.chat.model.routing.QualitySignal;
import org.apache.flink.agents.api.chat.model.routing.RoutingCandidateValidator;
import org.apache.flink.agents.api.chat.model.routing.RoutingStrategy;
import org.apache.flink.agents.api.chat.model.routing.RoutingStrategyType;
import org.apache.flink.agents.api.chat.model.routing.Strategies;
import org.apache.flink.agents.api.function.JavaFunctionUtils;
import org.apache.flink.agents.api.resource.PythonResourceDescriptor;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.SerializableResource;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.apache.flink.agents.api.skills.Skills;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameterInjection;
import org.apache.flink.agents.api.tools.ToolParameterInjectionValidator;
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.plan.actions.ChatModelAction;
import org.apache.flink.agents.plan.actions.ContextRetrievalAction;
import org.apache.flink.agents.plan.actions.DecisionModelAction;
import org.apache.flink.agents.plan.actions.ToolCallAction;
import org.apache.flink.agents.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agents.plan.serializer.AgentPlanJsonDeserializer;
import org.apache.flink.agents.plan.serializer.AgentPlanJsonSerializer;
import org.apache.flink.agents.plan.subagent.InternalSubagentCompilationHelper;
import org.apache.flink.agents.plan.subagent.InternalSubagentPlans;
import org.apache.flink.agents.plan.subagent.SubagentConstants;
import org.apache.flink.agents.plan.tools.FunctionTool;
import org.apache.flink.agents.plan.tools.bash.BashTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import static org.apache.flink.agents.api.resource.ResourceType.MCP_SERVER;
import static org.apache.flink.agents.api.resource.ResourceType.PROMPT;
import static org.apache.flink.agents.api.resource.ResourceType.TOOL;

/** Agent plan compiled from user defined agent. */
@JsonSerialize(using = AgentPlanJsonSerializer.class)
@JsonDeserialize(using = AgentPlanJsonDeserializer.class)
public class AgentPlan implements Serializable {

    private static final ObjectMapper MAPPER = JacksonMapperFactory.builder().build();

    private static final Logger LOG = LoggerFactory.getLogger(AgentPlan.class);
    private static final String JAVA_MCP_SERVER_CLASS_NAME =
            "org.apache.flink.agents.integrations.mcp.MCPServer";
    private static final String ROUTER_SKILL_BINDINGS_CONFIG_KEY = "_router_skill_bindings";
    private static final String DEFAULT_CHAT_MODEL = "_default_chat_model";

    /** Mapping from action name to action itself. */
    private Map<String, Action> actions;

    /** Two-level mapping of resource type to resource name to resource provider. */
    private Map<ResourceType, Map<String, ResourceProvider>> resourceProviders;

    /** User-visible agent identity used for observability. */
    private String agentName;

    private AgentConfiguration config;

    public AgentPlan(Map<String, Action> actions) {
        this.actions = Collections.unmodifiableMap(new LinkedHashMap<>(actions));
        this.resourceProviders = new HashMap<>();
        this.config = new AgentConfiguration();
    }

    public AgentPlan(
            Map<String, Action> actions,
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders) {
        this.actions = Collections.unmodifiableMap(new LinkedHashMap<>(actions));
        this.resourceProviders = resourceProviders;
        this.config = new AgentConfiguration();
        validateRoutingStrategies();
    }

    public AgentPlan(
            Map<String, Action> actions,
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            AgentConfiguration config) {
        this(actions, resourceProviders, config, null);
    }

    public AgentPlan(
            Map<String, Action> actions,
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            AgentConfiguration config,
            String agentName) {
        this.actions = Collections.unmodifiableMap(new LinkedHashMap<>(actions));
        this.resourceProviders = resourceProviders;
        this.config = config;
        this.agentName = agentName;
        validateRoutingStrategies();
    }

    /**
     * Constructor that creates an AgentPlan from an Agent instance by scanning for all types of
     * annotations.
     *
     * @param agent the agent instance to scan for actions
     * @throws Exception if there's an error creating actions from the agent
     */
    public AgentPlan(Agent agent) throws Exception {
        this(agent, new AgentConfiguration());
    }

    public AgentPlan(Agent agent, AgentConfiguration config) throws Exception {
        this(agent, config, defaultAgentName(agent));
    }

    public AgentPlan(Agent agent, AgentConfiguration config, String agentName) throws Exception {
        this.actions = new LinkedHashMap<>();
        this.resourceProviders = new HashMap<>();
        this.config = config;

        // Track visited agents for sub-agent cycle detection and plan reuse. The root owns the
        // thread-local state and is responsible for clearing it.
        boolean owner = InternalSubagentCompilationHelper.begin(agent);
        try {
            Map<String, Map<String, Object>> routerSkillBindings = extractActionsFromAgent(agent);
            extractResourceProvidersFromAgent(agent, routerSkillBindings);
            addBuiltInTools();
        } finally {
            if (owner) {
                InternalSubagentCompilationHelper.end();
            }
        }
        this.actions = Collections.unmodifiableMap(new LinkedHashMap<>(actions));
        this.agentName = agentName != null ? agentName : defaultAgentName(agent);
        validateRoutingStrategies();
    }

    public Map<String, Action> getActions() {
        return actions;
    }

    public Map<String, Object> getActionConfig(String actionName) {
        return actions.get(actionName).getConfig();
    }

    public Object getActionConfigValue(String actionName, String key) {
        return Objects.requireNonNull(actions.get(actionName).getConfig()).get(key);
    }

    public Map<ResourceType, Map<String, ResourceProvider>> getResourceProviders() {
        return resourceProviders;
    }

    public String getAgentName() {
        return agentName;
    }

    public AgentConfiguration getConfig() {
        return config;
    }

    public Map<String, Object> getConfigData() {
        return config.getConfData();
    }

    private void writeObject(ObjectOutputStream out) throws IOException {
        String serializedStr = MAPPER.writeValueAsString(this);
        out.writeUTF(serializedStr);
    }

    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
        String serializedStr = in.readUTF();
        AgentPlan agentPlan = MAPPER.readValue(serializedStr, AgentPlan.class);
        this.actions = Collections.unmodifiableMap(new LinkedHashMap<>(agentPlan.getActions()));
        this.resourceProviders = agentPlan.getResourceProviders();
        this.agentName = agentPlan.getAgentName();
        this.config = agentPlan.getConfig();
    }

    private static String defaultAgentName(Agent agent) {
        String simpleName = agent.getClass().getSimpleName();
        return simpleName == null || simpleName.isEmpty() ? agent.getClass().getName() : simpleName;
    }

    private void extractActions(
            String actionName,
            String[] triggerConditions,
            org.apache.flink.agents.plan.Function function,
            Map<String, Object> config)
            throws Exception {
        Action action =
                new Action(
                        actionName,
                        function,
                        triggerConditions == null ? null : Arrays.asList(triggerConditions),
                        config);
        registerAction(action);
    }

    private void addBuiltAction(Action action) {
        registerAction(action);
    }

    private void registerAction(Action action) {
        if (actions.containsKey(action.getName())) {
            throw new IllegalStateException("Duplicate action name '" + action.getName() + "'.");
        }
        actions.put(action.getName(), action);
    }

    private Map<String, Map<String, Object>> extractActionsFromAgent(Agent agent) throws Exception {
        // Add built-in actions
        addBuiltAction(ChatModelAction.getChatModelAction());
        addBuiltAction(DecisionModelAction.getDecisionModelAction());
        addBuiltAction(ToolCallAction.getToolCallAction());
        addBuiltAction(ContextRetrievalAction.getContextRetrievalAction());

        Class<?> agentClass = agent.getClass();
        // getDeclaredMethods()/getDeclaredFields() skip inherited @Action members; reject loudly.
        rejectInheritedActions(agentClass);

        // @Action on a method: the method body is the native Java implementation.
        for (Method method : agentClass.getDeclaredMethods()) {
            org.apache.flink.agents.api.annotation.Action actionAnnotation =
                    method.getAnnotation(org.apache.flink.agents.api.annotation.Action.class);
            if (actionAnnotation == null) {
                continue;
            }
            org.apache.flink.agents.plan.Function execFunction =
                    new org.apache.flink.agents.plan.JavaFunction(
                            method.getDeclaringClass(),
                            method.getName(),
                            method.getParameterTypes());
            extractActions(
                    resolveActionName(actionAnnotation.name(), method.getName()),
                    actionAnnotation.value(),
                    execFunction,
                    null);
        }

        // @Action on a field: the field value is the cross-language target descriptor.
        for (Field field : agentClass.getDeclaredFields()) {
            org.apache.flink.agents.api.annotation.Action actionAnnotation =
                    field.getAnnotation(org.apache.flink.agents.api.annotation.Action.class);
            if (actionAnnotation == null) {
                continue;
            }
            org.apache.flink.agents.api.function.Function descriptor =
                    readActionDescriptorField(field);
            extractActions(
                    resolveActionName(actionAnnotation.name(), field.getName()),
                    actionAnnotation.value(),
                    toPlanFunction(descriptor),
                    null);
        }

        Map<String, Map<String, Object>> routerSkillBindings = new LinkedHashMap<>();
        for (var action : agent.getActions().entrySet()) {
            String actionName = action.getKey();
            var definition = action.getValue();
            Map<String, Object> rawConfig = definition.f2;
            Map<String, Object> actionConfig = rawConfig;
            if (rawConfig != null && rawConfig.containsKey(ROUTER_SKILL_BINDINGS_CONFIG_KEY)) {
                Map<String, Object> clonedConfig = new HashMap<>(rawConfig);
                Object extracted = clonedConfig.remove(ROUTER_SKILL_BINDINGS_CONFIG_KEY);
                if (extracted instanceof Map) {
                    for (Map.Entry<?, ?> entry : ((Map<?, ?>) extracted).entrySet()) {
                        if (entry.getKey() instanceof String && entry.getValue() instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> binding = (Map<String, Object>) entry.getValue();
                            routerSkillBindings.put((String) entry.getKey(), binding);
                        }
                    }
                }
                actionConfig = clonedConfig.isEmpty() ? null : clonedConfig;
            }
            extractActions(actionName, definition.f0, toPlanFunction(definition.f1), actionConfig);
        }
        return routerSkillBindings;
    }

    private static String resolveActionName(String override, String memberName) {
        return override == null || override.isEmpty() ? memberName : override;
    }

    /** Reject any {@code @Action} declared on a superclass; it must sit on the concrete agent. */
    private static void rejectInheritedActions(Class<?> agentClass) {
        for (Class<?> parent = agentClass.getSuperclass();
                parent != null && parent != Agent.class;
                parent = parent.getSuperclass()) {
            for (Method inherited : parent.getDeclaredMethods()) {
                rejectInheritedAction(parent, inherited.getName(), inherited);
            }
            for (Field inherited : parent.getDeclaredFields()) {
                rejectInheritedAction(parent, inherited.getName(), inherited);
            }
        }
    }

    private static void rejectInheritedAction(
            Class<?> parent, String memberName, AnnotatedElement element) {
        if (element.isAnnotationPresent(org.apache.flink.agents.api.annotation.Action.class)) {
            throw new IllegalStateException(
                    "Inherited @Action '"
                            + parent.getName()
                            + "#"
                            + memberName
                            + "' is not supported; declare on the concrete agent.");
        }
    }

    /**
     * Read an {@code @Action}-annotated field as an api-layer {@link
     * org.apache.flink.agents.api.function.Function} descriptor. The field must be {@code static
     * final} and hold a non-null descriptor; anything else fails with an actionable error at plan
     * construction. Cross-language target resolution stays deferred to the runtime boundary that
     * owns the real user-code classloader or Python interpreter.
     */
    private static org.apache.flink.agents.api.function.Function readActionDescriptorField(
            Field field) throws IllegalAccessException {
        int modifiers = field.getModifiers();
        if (!Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers)) {
            throw new IllegalStateException(
                    "@Action field '"
                            + field.getName()
                            + "' must be declared 'static final' and hold a Function descriptor.");
        }
        field.setAccessible(true);
        Object value = field.get(null);
        if (value == null) {
            throw new IllegalStateException(
                    "@Action field '" + field.getName() + "' must hold a non-null descriptor.");
        }
        if (!(value instanceof org.apache.flink.agents.api.function.Function)) {
            throw new IllegalStateException(
                    "@Action field '"
                            + field.getName()
                            + "' must hold an api-layer Function descriptor (for example "
                            + "PythonFunction or JavaFunction), but got "
                            + value.getClass().getName()
                            + ".");
        }
        return (org.apache.flink.agents.api.function.Function) value;
    }

    private static ResourceDescriptor requireResourceDescriptor(
            String name, ResourceType type, Object value) {
        if (!(value instanceof ResourceDescriptor)) {
            throw new IllegalStateException(
                    String.format(
                            "Resource '%s' of type %s must be a ResourceDescriptor when added via"
                                    + " Agent.addResource, but got %s",
                            name, type, value == null ? "null" : value.getClass().getName()));
        }
        return (ResourceDescriptor) value;
    }

    private void extractResource(ResourceType type, Method method) throws Exception {
        extractResource(type, method, null, false);
    }

    private void extractResource(
            ResourceType type,
            Method method,
            Function<ResourceDescriptor, ResourceDescriptor> descriptorDecorator,
            boolean isPython)
            throws Exception {
        String name = method.getName();
        ResourceDescriptor descriptor = (ResourceDescriptor) method.invoke(null);

        descriptor =
                descriptorDecorator != null ? descriptorDecorator.apply(descriptor) : descriptor;

        addResourceProvider(createDescriptorResourceProvider(name, type, descriptor, isPython));
    }

    private ResourceProvider createDescriptorResourceProvider(
            String name, ResourceType type, ResourceDescriptor descriptor) {
        return createDescriptorResourceProvider(name, type, descriptor, false);
    }

    private ResourceProvider createDescriptorResourceProvider(
            String name, ResourceType type, ResourceDescriptor descriptor, boolean isPython) {
        if (isPython || isPythonResource(descriptor)) {
            return new PythonResourceProvider(name, type, descriptor);
        }
        if (type == ResourceType.MODEL_ROUTER) {
            // A router declaration carries a placeholder for its class. The plan names the router
            // resource before it creates the provider, as extractJavaMCPServer does for a Java MCP
            // server.
            descriptor =
                    org.apache.flink.agents.plan.routing.ModelRouter.resourceDescriptor(descriptor);
        }
        return new JavaResourceProvider(name, type, descriptor);
    }

    private boolean isPythonResource(ResourceDescriptor descriptor) {
        return "python".equals(descriptor.getLanguage());
    }

    private void extractTool(Method method) throws Exception {
        String name = method.getName();

        FunctionTool tool = FunctionTool.fromStaticMethod(method);
        JavaSerializableResourceProvider provider =
                JavaSerializableResourceProvider.createResourceProvider(name, TOOL, tool);

        addResourceProvider(provider);
    }

    private void extractJavaMCPServer(Method method) throws Exception {
        // Use reflection to handle MCP classes to support Java 11 without MCP
        String name = method.getName();

        ResourceDescriptor descriptor = (ResourceDescriptor) method.invoke(null);
        descriptor =
                new ResourceDescriptor(
                        descriptor.getModule(),
                        JAVA_MCP_SERVER_CLASS_NAME,
                        new HashMap<>(descriptor.getInitialArguments()));
        addResourceProvider(new JavaResourceProvider(name, MCP_SERVER, descriptor));
    }

    private void extractResourceProvidersFromAgent(
            Agent agent, Map<String, Map<String, Object>> routerSkillBindings) throws Exception {
        Class<?> agentClass = agent.getClass();

        // Collect @Skills methods into a sorted staging map (getDeclaredMethods() order is
        // non-deterministic across JDKs / class layouts).
        Map<String, Skills> annotationSkills = new java.util.TreeMap<>();

        // Scan fields for @Tool resources.
        for (Field field : agentClass.getDeclaredFields()) {
            field.setAccessible(true); // Allow access to private fields

            String errMsg =
                    "Failed to access field "
                            + field.getName()
                            + " in agent class "
                            + agentClass.getName();

            // Check for @Tool annotation
            if (field.isAnnotationPresent(Tool.class)) {
                String resourceName = field.getName();

                try {
                    Object fieldValue = field.get(agent);
                    if (fieldValue instanceof Resource) {
                        Resource resource = (Resource) fieldValue;
                        ResourceProvider provider =
                                createResourceProvider(resourceName, TOOL, resource, agentClass);
                        addResourceProvider(provider);
                    }
                } catch (IllegalAccessException e) {
                    throw new Exception(errMsg, e);
                }
            }
        }

        // Scan static methods annotated with @Tool, @Prompt, @ChatModelSetup, etc.
        for (Method method : agentClass.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Tool.class)
                    && Modifier.isStatic(method.getModifiers())) {
                extractTool(method);
            } else if (method.isAnnotationPresent(Prompt.class)) {
                String promptName = method.getName();
                SerializableResource prompt = (SerializableResource) method.invoke(null);

                JavaSerializableResourceProvider provider =
                        JavaSerializableResourceProvider.createResourceProvider(
                                promptName, PROMPT, prompt);

                addResourceProvider(provider);
            } else if (method.isAnnotationPresent(ChatModelSetup.class)) {
                extractResource(ResourceType.CHAT_MODEL, method);
            } else if (method.isAnnotationPresent(ChatModelConnection.class)) {
                extractResource(ResourceType.CHAT_MODEL_CONNECTION, method);
            } else if (method.isAnnotationPresent(DecisionModelSetup.class)) {
                extractResource(ResourceType.DECISION_MODEL, method);
            } else if (method.isAnnotationPresent(DecisionModelConnection.class)) {
                extractResource(ResourceType.DECISION_MODEL_CONNECTION, method);
            } else if (method.isAnnotationPresent(EmbeddingModelSetup.class)) {
                extractResource(ResourceType.EMBEDDING_MODEL, method);
            } else if (method.isAnnotationPresent(EmbeddingModelConnection.class)) {
                extractResource(ResourceType.EMBEDDING_MODEL_CONNECTION, method);
            } else if (method.isAnnotationPresent(VectorStore.class)) {
                extractResource(ResourceType.VECTOR_STORE, method);
            } else if (method.isAnnotationPresent(MediaModelConnection.class)) {
                extractResource(ResourceType.MEDIA_MODEL_CONNECTION, method);
            } else if (method.isAnnotationPresent(MediaModelSetup.class)) {
                extractResource(ResourceType.MEDIA_MODEL, method);
            } else if (method.isAnnotationPresent(RerankModel.class)) {
                extractResource(ResourceType.RERANK_MODEL, method);
            } else if (method.isAnnotationPresent(
                            org.apache.flink.agents.api.annotation.Skills.class)
                    && Modifier.isStatic(method.getModifiers())) {
                Object value = method.invoke(null);
                if (!(value instanceof Skills)) {
                    throw new IllegalStateException(
                            "@Skills method "
                                    + method.getName()
                                    + " must return org.apache.flink.agents.api.skills.Skills");
                }
                annotationSkills.put(method.getName(), (Skills) value);
            } else if (method.isAnnotationPresent(MCPServer.class)) {
                // Check the MCPServer annotation version to determine which version to use.
                MCPServer MCPServerAnnotation = method.getAnnotation(MCPServer.class);
                String lang = MCPServerAnnotation.lang();
                int javaVersion = Runtime.version().feature();

                if (lang.equalsIgnoreCase("auto")) {
                    lang = javaVersion >= 17 ? "java" : "python";
                } else if (lang.equalsIgnoreCase("java") && javaVersion < 17) {
                    throw new UnsupportedOperationException(
                            "Java version is less than 17, please use python MCP server.");
                }

                if (lang.equalsIgnoreCase("java")) {
                    extractJavaMCPServer(method);
                } else {
                    LOG.warn(
                            "Using the Python MCP server with cross-language support. The Java version is "
                                    + javaVersion);
                    extractResource(
                            ResourceType.MCP_SERVER,
                            method,
                            desc ->
                                    new PythonResourceDescriptor(
                                            "flink_agents.integrations.mcp.mcp",
                                            "MCPServer",
                                            new HashMap<>(desc.getInitialArguments())),
                            true);
                }
            }
        }

        // Seed the merge with the sorted @Skills methods: the LinkedHashMap copy constructor
        // inserts them in annotationSkills' (method-name) order. Environment and agent resources
        // are appended afterwards, in that order; later sources win on duplicate skill names
        // (see {@link #addSkills(Map)}).
        Map<String, Skills> skillsObjects = new LinkedHashMap<>(annotationSkills);

        // Phase 2B: extract all non-AGENT resources first so we can push an unaugmented
        // AncestorFrame before compiling ResourceType.AGENT sub-agents.
        Map<String, Object> agentEntries = Collections.emptyMap();
        for (Map.Entry<ResourceType, Map<String, Object>> entry : agent.getResources().entrySet()) {
            ResourceType type = entry.getKey();
            if (type == ResourceType.AGENT) {
                agentEntries = entry.getValue();
                continue;
            }
            if (type == PROMPT) {
                for (Map.Entry<String, Object> kv : entry.getValue().entrySet()) {
                    JavaSerializableResourceProvider provider =
                            JavaSerializableResourceProvider.createResourceProvider(
                                    kv.getKey(), PROMPT, (SerializableResource) kv.getValue());

                    addResourceProvider(provider);
                }
            } else if (type == TOOL) {
                for (Map.Entry<String, Object> kv : entry.getValue().entrySet()) {
                    String resourceName = kv.getKey();
                    Object value = kv.getValue();
                    if (value instanceof org.apache.flink.agents.api.tools.FunctionTool) {
                        registerApiFunctionTool(
                                resourceName,
                                (org.apache.flink.agents.api.tools.FunctionTool) value);
                    } else if (value instanceof SerializableResource) {
                        // Plan-layer tools added directly (MCP-generated, etc.) — pass through.
                        addResourceProvider(
                                JavaSerializableResourceProvider.createResourceProvider(
                                        resourceName, TOOL, (SerializableResource) value));
                    } else {
                        throw new IllegalStateException(
                                "Unsupported tool resource '" + resourceName + "': " + value);
                    }
                }
            } else if (type == ResourceType.SKILLS) {
                for (Map.Entry<String, Object> kv : entry.getValue().entrySet()) {
                    if (kv.getValue() instanceof Skills) {
                        // Re-insert instead of overwriting in place: a name already seeded from a
                        // @Skills method would otherwise keep its annotation-time slot, and the
                        // flattened source order decides which declaration wins.
                        skillsObjects.remove(kv.getKey());
                        skillsObjects.put(kv.getKey(), (Skills) kv.getValue());
                    }
                }
            } else if (type == MCP_SERVER) {
                for (Map.Entry<String, Object> kv : entry.getValue().entrySet()) {
                    String name = kv.getKey();
                    ResourceDescriptor descriptor =
                            requireResourceDescriptor(name, type, kv.getValue());
                    if (!isPythonResource(descriptor)) {
                        throw new UnsupportedOperationException(
                                "Adding a Java MCP server via Agent.addResource is not supported."
                                        + " Declare it with a @MCPServer-annotated static method on"
                                        + " your Agent class so its tools and prompts can be"
                                        + " discovered.");
                    }
                    addResourceProvider(new PythonResourceProvider(name, MCP_SERVER, descriptor));
                }
            } else {
                for (Map.Entry<String, Object> kv : entry.getValue().entrySet()) {
                    ResourceDescriptor descriptor =
                            requireResourceDescriptor(kv.getKey(), type, kv.getValue());
                    addResourceProvider(
                            createDescriptorResourceProvider(kv.getKey(), type, descriptor));
                }
            }
        }

        // Snapshot unaugmented CHAT_MODELs (excluding _default_chat_model), MODEL_ROUTER names,
        // and SKILLS sources before compiling ResourceType.AGENT children.
        Map<String, ResourceDescriptor> unaugmentedChatModels = new LinkedHashMap<>();
        for (Map.Entry<String, ResourceProvider> kv :
                resourceProviders
                        .getOrDefault(ResourceType.CHAT_MODEL, Collections.emptyMap())
                        .entrySet()) {
            if (DEFAULT_CHAT_MODEL.equals(kv.getKey())) {
                continue;
            }
            ResourceDescriptor desc = descriptorOf(kv.getValue());
            if (desc != null) {
                unaugmentedChatModels.put(kv.getKey(), desc);
            }
        }
        Set<String> modelRouterNames =
                new LinkedHashSet<>(
                        resourceProviders
                                .getOrDefault(ResourceType.MODEL_ROUTER, Collections.emptyMap())
                                .keySet());
        LinkedHashSet<SkillSourceSpec> ownSkillSourceSet = new LinkedHashSet<>();
        for (Skills s : skillsObjects.values()) {
            ownSkillSourceSet.addAll(s.getSources());
        }
        List<SkillSourceSpec> ownSkillSources = new ArrayList<>(ownSkillSourceSet);
        InternalSubagentCompilationHelper.AncestorFrame frame =
                new InternalSubagentCompilationHelper.AncestorFrame(
                        InternalSubagentCompilationHelper.currentDepth(),
                        unaugmentedChatModels,
                        modelRouterNames,
                        ownSkillSources,
                        ownSkillSources);

        // Phase 2C: compile ResourceType.AGENT children under the unaugmented snapshot.
        InternalSubagentCompilationHelper.pushFrame(frame);
        try {
            for (Map.Entry<String, Object> kv : agentEntries.entrySet()) {
                String name = kv.getKey();
                ResourceDescriptor descriptor =
                        requireResourceDescriptor(name, ResourceType.AGENT, kv.getValue());
                descriptor =
                        InternalSubagentPlans.compile(
                                name, descriptor, child -> new AgentPlan(child, this.config));
                addResourceProvider(
                        createDescriptorResourceProvider(name, ResourceType.AGENT, descriptor));
            }
        } finally {
            InternalSubagentCompilationHelper.popFrame();
        }

        // Phase 2E: augment router candidates AFTER AGENT compilation and BEFORE
        // addSkills / addBuiltInTools / validateRoutingStrategies.
        List<InternalSubagentCompilationHelper.AncestorFrame> localizedAllOwners =
                new ArrayList<>();
        List<InternalSubagentCompilationHelper.AncestorFrame> localizedSkillBearingOwners =
                new ArrayList<>();
        augmentRouterCandidates(
                routerSkillBindings, localizedAllOwners, localizedSkillBearingOwners);

        List<SkillSourceSpec> prependSkillSources = new ArrayList<>();
        if (!skillsObjects.isEmpty()) {
            // Case 1: child has own SKILLS shadowing <root>._skills_config.
            boolean hasExplicitSkillNames = hasAnyExplicitSkillNames(routerSkillBindings);
            List<InternalSubagentCompilationHelper.AncestorFrame> ownersToMerge =
                    new ArrayList<>(localizedSkillBearingOwners);
            if (hasExplicitSkillNames) {
                Set<Integer> seenDepths = new HashSet<>();
                for (InternalSubagentCompilationHelper.AncestorFrame owner : ownersToMerge) {
                    seenDepths.add(owner.getDepth());
                }
                for (InternalSubagentCompilationHelper.AncestorFrame owner : localizedAllOwners) {
                    if (seenDepths.add(owner.getDepth())) {
                        ownersToMerge.add(owner);
                    }
                }
            }
            ownersToMerge.sort(
                    Comparator.comparingInt(
                            InternalSubagentCompilationHelper.AncestorFrame::getDepth));
            LinkedHashSet<SkillSourceSpec> deduped = new LinkedHashSet<>();
            for (InternalSubagentCompilationHelper.AncestorFrame owner : ownersToMerge) {
                deduped.addAll(owner.getEffectiveSkillSources());
            }
            prependSkillSources.addAll(deduped);
        } else if (!localizedAllOwners.isEmpty()) {
            // Case 2 & Case 3: child has no own SKILLS but localized at least one candidate;
            // always record NEAREST_INHERITED_SKILLS dependency.
            List<SkillSourceSpec> childInheritedSkills =
                    InternalSubagentCompilationHelper.recordInheritedSkillsDependency();
            List<InternalSubagentCompilationHelper.AncestorFrame> divergentOwners =
                    new ArrayList<>();
            for (InternalSubagentCompilationHelper.AncestorFrame owner :
                    localizedSkillBearingOwners) {
                if (!Objects.equals(owner.getEffectiveSkillSources(), childInheritedSkills)) {
                    divergentOwners.add(owner);
                }
            }
            if (!divergentOwners.isEmpty()) {
                divergentOwners.sort(
                        Comparator.comparingInt(
                                InternalSubagentCompilationHelper.AncestorFrame::getDepth));
                LinkedHashSet<SkillSourceSpec> deduped = new LinkedHashSet<>();
                for (InternalSubagentCompilationHelper.AncestorFrame owner : divergentOwners) {
                    deduped.addAll(owner.getEffectiveSkillSources());
                }
                deduped.addAll(childInheritedSkills);
                prependSkillSources.addAll(deduped);
            }
        }

        addSkills(skillsObjects, prependSkillSources);
    }

    private static boolean hasAnyExplicitSkillNames(
            Map<String, Map<String, Object>> routerSkillBindings) {
        for (Map<String, Object> binding : routerSkillBindings.values()) {
            Object rawSkills = binding.get("skills");
            if (rawSkills instanceof List && !((List<?>) rawSkills).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean descriptorHasSkills(ResourceDescriptor descriptor) {
        if (descriptor.getInitialArguments() == null) {
            return false;
        }
        Object skills = descriptor.getArgument("skills");
        if (skills instanceof List && !((List<?>) skills).isEmpty()) {
            return true;
        }
        return !BaseChatModelSetup.toSkillSourceSpecs(descriptor.getArgument("skills_sources"))
                .isEmpty();
    }

    private void augmentRouterCandidates(
            Map<String, Map<String, Object>> routerSkillBindings,
            List<InternalSubagentCompilationHelper.AncestorFrame> localizedAllOwners,
            List<InternalSubagentCompilationHelper.AncestorFrame> localizedSkillBearingOwners) {
        if (routerSkillBindings.isEmpty()) {
            return;
        }
        Set<Integer> seenAllDepths = new HashSet<>();
        Set<Integer> seenSkillBearingDepths = new HashSet<>();
        Map<String, ResourceProvider> routerProviders =
                resourceProviders.getOrDefault(ResourceType.MODEL_ROUTER, Collections.emptyMap());

        for (Map.Entry<String, Map<String, Object>> entry : routerSkillBindings.entrySet()) {
            ResourceProvider routerProvider = routerProviders.get(entry.getKey());
            ResourceDescriptor routerDesc = descriptorOf(routerProvider);
            if (routerDesc == null || routerDesc.getInitialArguments() == null) {
                continue;
            }
            Object rawCandidates = routerDesc.getArgument(ModelRouter.CANDIDATES_KEY);
            if (!(rawCandidates instanceof List)) {
                continue;
            }

            Map<String, Object> binding = entry.getValue();
            List<String> bindingSkillNames = new ArrayList<>();
            Object rawBindingSkills = binding.get("skills");
            if (rawBindingSkills instanceof List) {
                for (Object item : (List<?>) rawBindingSkills) {
                    if (item instanceof String) {
                        bindingSkillNames.add((String) item);
                    }
                }
            }
            List<SkillSourceSpec> bindingSkillSources =
                    BaseChatModelSetup.toSkillSourceSpecs(binding.get("skills_sources"));
            if (bindingSkillNames.isEmpty() && bindingSkillSources.isEmpty()) {
                continue;
            }

            for (Object rawCandidate : (List<?>) rawCandidates) {
                if (!(rawCandidate instanceof String)) {
                    continue;
                }
                String candidateName = (String) rawCandidate;
                ResourceDescriptor baseDesc = null;
                Map<String, ResourceProvider> chatProviders =
                        resourceProviders.getOrDefault(
                                ResourceType.CHAT_MODEL, Collections.emptyMap());
                ResourceProvider existing = chatProviders.get(candidateName);
                if (existing != null) {
                    baseDesc = descriptorOf(existing);
                } else if (routerProviders.containsKey(candidateName)) {
                    // Local MODEL_ROUTER shadows <root>, matching ResourceCache.
                    continue;
                } else if (InternalSubagentCompilationHelper.hasAncestors()) {
                    InternalSubagentCompilationHelper.CandidateLookupResult lookup =
                            InternalSubagentCompilationHelper.lookupRootCandidate(candidateName);
                    if (lookup.isFound()) {
                        baseDesc = lookup.getDescriptor();
                        InternalSubagentCompilationHelper.AncestorFrame ownerFrame =
                                lookup.getOwnerFrame();
                        if (seenAllDepths.add(ownerFrame.getDepth())) {
                            localizedAllOwners.add(ownerFrame);
                        }
                        if (descriptorHasSkills(baseDesc)
                                && seenSkillBearingDepths.add(ownerFrame.getDepth())) {
                            localizedSkillBearingOwners.add(ownerFrame);
                        }
                    }
                }
                if (baseDesc == null) {
                    continue;
                }

                Map<String, Object> clonedArgs =
                        baseDesc.getInitialArguments() == null
                                ? new HashMap<>()
                                : new HashMap<>(baseDesc.getInitialArguments());
                if (!bindingSkillNames.isEmpty()) {
                    LinkedHashSet<String> mergedSkills = new LinkedHashSet<>();
                    Object existingSkills = clonedArgs.get("skills");
                    if (existingSkills instanceof List) {
                        for (Object item : (List<?>) existingSkills) {
                            if (item instanceof String) {
                                mergedSkills.add((String) item);
                            }
                        }
                    }
                    mergedSkills.addAll(bindingSkillNames);
                    clonedArgs.put("skills", new ArrayList<>(mergedSkills));
                }
                if (!bindingSkillSources.isEmpty()) {
                    LinkedHashSet<SkillSourceSpec> mergedSources =
                            new LinkedHashSet<>(
                                    BaseChatModelSetup.toSkillSourceSpecs(
                                            clonedArgs.get("skills_sources")));
                    mergedSources.addAll(bindingSkillSources);
                    clonedArgs.put("skills_sources", new ArrayList<>(mergedSources));
                }

                ResourceDescriptor augmented =
                        ResourceDescriptor.fromJson(
                                baseDesc.getLanguage(),
                                baseDesc.getModule(),
                                baseDesc.getClazz(),
                                clonedArgs);
                addResourceProvider(
                        createDescriptorResourceProvider(
                                candidateName, ResourceType.CHAT_MODEL, augmented));
            }
        }
    }

    private void addBuiltInTools() {
        boolean needsBash =
                resourceProviders.getOrDefault(ResourceType.CHAT_MODEL, Map.of()).values().stream()
                        .map(AgentPlan::descriptorOf)
                        .filter(Objects::nonNull)
                        .anyMatch(
                                descriptor -> {
                                    List<String> tools = descriptor.getArgument("tools");
                                    return tools != null && tools.contains(Skills.BASH_TOOL);
                                });
        if (!needsBash) {
            return;
        }
        if (!resourceProviders.getOrDefault(TOOL, Map.of()).containsKey(Skills.BASH_TOOL)) {
            addResourceProvider(
                    new JavaResourceProvider(
                            Skills.BASH_TOOL,
                            TOOL,
                            new ResourceDescriptor(BashTool.class.getName(), new HashMap<>())));
        }
    }

    /**
     * Mirror of Python {@code _add_skills}: register the merged Skills config under {@link
     * Skills#SKILLS_CONFIG} plus the built-in {@code load_skill} tool.
     *
     * <p>{@code LoadSkillTool} lives in the runtime module and is referenced by FQN string to avoid
     * a reverse dependency.
     */
    private void addSkills(Map<String, Skills> skillsObjects, List<SkillSourceSpec> prependSources)
            throws Exception {
        if (skillsObjects.isEmpty() && prependSources.isEmpty()) {
            return;
        }

        addResourceProvider(
                new JavaResourceProvider(
                        Skills.LOAD_SKILL_TOOL,
                        ResourceType.TOOL,
                        new ResourceDescriptor(
                                "org.apache.flink.agents.runtime.skill.LoadSkillTool",
                                new HashMap<>())));

        // Merge sources in insertion order: inherited ancestor sources (when localizing
        // skill-bearing candidates or combining skillNames + Skills) → @Skills methods (sorted
        // by name) → environment resources → agent resources. Later sources win on duplicate
        // skill names, matching Python's level-aware precedence.
        LinkedHashSet<SkillSourceSpec> sources = new LinkedHashSet<>(prependSources);
        for (String key : skillsObjects.keySet()) {
            sources.addAll(skillsObjects.get(key).getSources());
        }
        Skills merged = new Skills(new ArrayList<>(sources));
        addResourceProvider(
                JavaSerializableResourceProvider.createResourceProvider(
                        Skills.SKILLS_CONFIG, ResourceType.SKILLS, merged));
    }

    /**
     * Creates an appropriate ResourceProvider based on the resource type and whether it's
     * serializable.
     */
    private ResourceProvider createResourceProvider(
            String name, ResourceType type, Resource resource, Class<?> agentClass)
            throws Exception {
        if (resource instanceof SerializableResource) {
            // For serializable resources, use JavaSerializableResourceProvider
            SerializableResource serializableResource = (SerializableResource) resource;
            return JavaSerializableResourceProvider.createResourceProvider(
                    name, type, serializableResource);
        } else {
            throw new UnsupportedOperationException(
                    "Only support declared SerializableResource as field of Agent.");
        }
    }

    /** Adds a resource provider to the resourceProviders map. */
    private void addResourceProvider(ResourceProvider provider) {
        checkNoRouterModelNameClash(provider);
        checkToolNameNotReserved(provider);
        resourceProviders
                .computeIfAbsent(provider.getType(), k -> new HashMap<>())
                .put(provider.getName(), provider);
    }

    /**
     * A tool name must not carry the reserved {@code _subagent_} prefix: sub-agent callables are
     * exposed to the model under that prefix, and dispatch routes any prefixed call to the {@code
     * AGENT} namespace, so a tool registered under the prefix could never be called. Fail clearly
     * at plan-construction time rather than at call time.
     */
    private void checkToolNameNotReserved(ResourceProvider provider) {
        if (provider.getType() == TOOL
                && provider.getName().startsWith(SubagentConstants.TOOL_NAME_PREFIX)) {
            throw new IllegalArgumentException(
                    String.format(
                            "Tool name '%s' must not start with the reserved prefix '%s',"
                                    + " which identifies sub-agent callables.",
                            provider.getName(), SubagentConstants.TOOL_NAME_PREFIX));
        }
    }

    /**
     * A name must not be registered as both a {@link ResourceType#CHAT_MODEL} and a {@link
     * ResourceType#MODEL_ROUTER}: an agent references either by putting it in {@code
     * ChatRequestEvent.model}, so a name that is both would resolve ambiguously. Fail clearly at
     * plan-construction time rather than at request time.
     */
    private void checkNoRouterModelNameClash(ResourceProvider provider) {
        final ResourceType conflicting;
        if (provider.getType() == ResourceType.MODEL_ROUTER) {
            conflicting = ResourceType.CHAT_MODEL;
        } else if (provider.getType() == ResourceType.CHAT_MODEL) {
            conflicting = ResourceType.MODEL_ROUTER;
        } else {
            return;
        }
        Map<String, ResourceProvider> existing = resourceProviders.get(conflicting);
        if (existing != null && existing.containsKey(provider.getName())) {
            throw new IllegalArgumentException(
                    String.format(
                            "Resource name '%s' is registered as both %s and %s; a name must not be"
                                    + " both a chat model and a model router.",
                            provider.getName(),
                            ResourceType.CHAT_MODEL,
                            ResourceType.MODEL_ROUTER));
        }
    }

    /**
     * Static routing-strategy constraints fail at plan construction — never per record. The
     * strategy travels as a language-neutral type tag plus arguments, so validation reads
     * declaration data directly: no reflective instantiation, whose failure modes previously let a
     * misconfigured strategy skip validation entirely.
     *
     * <p>{@code LLM_JUDGE}: the judge chat model must be registered (a typo'd name would otherwise
     * fail-and-abstain on every request, silently disabling routing — cf. {@link
     * #checkNoRouterModelNameClash}), and its descriptor must bind no prompt, tools, or skills — a
     * bound prompt would prepend an (unfilled) task prompt ahead of the verdict contract, bound
     * tools divert the reply into tool calls, and skills inject both a discovery prompt and tools,
     * each silently breaking verdict parsing on every request.
     *
     * <p>{@code CUSTOM}: the executor class must exist, implement {@link CustomRoutingExecutor},
     * and expose a supported constructor — checked without instantiation, so plan construction
     * never runs user constructors (or their static initializers).
     *
     * <p>{@code RULE_BASED}: rule shape and pattern validity are enforced by {@link
     * RoutingStrategy#validate()}, called below on the decoded declaration (the same rules the
     * fluent factories apply, so diagnostics match the builder's); this arm additionally checks
     * that every rule key names a declared candidate.
     *
     * <p>{@code DECISION_MODEL}: the decision-model setup must be registered (as for the judge, a
     * typo'd name would otherwise fail every request), and every candidate must carry a description
     * — the descriptions are the choice question's criteria, so a candidate without one is
     * invisible to the decision model.
     */
    private void validateRoutingStrategies() {
        if (resourceProviders == null) {
            return;
        }
        Map<String, ResourceProvider> routers = resourceProviders.get(ResourceType.MODEL_ROUTER);
        if (routers == null) {
            return;
        }
        Map<String, ResourceProvider> chatModels =
                resourceProviders.getOrDefault(ResourceType.CHAT_MODEL, Collections.emptyMap());
        Map<String, ResourceProvider> decisionModels =
                resourceProviders.getOrDefault(ResourceType.DECISION_MODEL, Collections.emptyMap());
        Map<String, ResourceProvider> decisionConnections =
                resourceProviders.getOrDefault(
                        ResourceType.DECISION_MODEL_CONNECTION, Collections.emptyMap());
        for (ResourceProvider provider : routers.values()) {
            // This is the one place the declaration rules are applied: the router resource decodes
            // a descriptor that passed here. Java- and Python-provided declarations carry the same
            // keys; a Python router with a Python target is checked by the Python plan compiler.
            ResourceDescriptor descriptor = descriptorOf(provider);
            if (descriptor == null) {
                continue;
            }
            if (descriptor.getInitialArguments() == null) {
                // The router resource reads its arguments without checks of its own, so a
                // descriptor with none has to fail here, named, rather than per routed request.
                throw new IllegalArgumentException(
                        String.format(
                                "Model router '%s' declares no arguments; it needs at least '%s'.",
                                provider.getName(), ModelRouter.CANDIDATES_KEY));
            }
            Object typeTagValue = descriptor.getArgument(ModelRouter.STRATEGY_TYPE_KEY);
            if (typeTagValue != null && !(typeTagValue instanceof String)) {
                // A hand-built or deserialized descriptor may carry any JSON type here; name the
                // router instead of surfacing a raw ClassCastException from the unchecked read.
                throw new IllegalArgumentException(
                        String.format(
                                "Model router '%s' declares '%s' as %s; expected a strategy type"
                                        + " tag string.",
                                provider.getName(),
                                ModelRouter.STRATEGY_TYPE_KEY,
                                typeTagValue.getClass().getSimpleName()));
            }
            String typeTag = (String) typeTagValue;
            String subject = String.format("Model router '%s'", provider.getName());
            // The escalation policy, if any: decoded with the router named, then held to the
            // declaration rules, so a hand-built descriptor fails here rather than per request.
            Escalation escalation =
                    Escalation.fromArguments(subject, descriptor.getInitialArguments())
                            .orElse(null);
            if (escalation != null) {
                escalation.validate(subject);
            }
            if (typeTag == null && escalation == null) {
                // Fail here, not per record on the TaskManager: a router with neither a strategy
                // nor escalation tiers has no way to pick a model.
                throw new IllegalArgumentException(
                        String.format(
                                "Model router '%s' declares no routing strategy ('%s' missing"
                                        + " from its descriptor) and no escalation tiers.",
                                provider.getName(), ModelRouter.STRATEGY_TYPE_KEY));
            }
            // The per-type argument rules run here, on the decoded declaration, so a structurally
            // invalid configuration (e.g. a judge without a judge model) fails plan construction
            // with the same message as build(). Tiers without a strategy start every request on
            // the first tier (see the plan-side ModelRouter).
            RoutingStrategy strategy;
            if (typeTag == null) {
                strategy = Strategies.rules(Collections.emptyMap());
            } else {
                strategy =
                        RoutingStrategy.parse(
                                RoutingStrategyType.fromTag(typeTag),
                                descriptor.getArgument(
                                        ModelRouter.STRATEGY_ARGS_KEY, Collections.emptyMap()),
                                descriptor.getArgument(ModelRouter.STRATEGY_EXECUTOR_CLASS_KEY));
                strategy.validate();
            }
            // The router resource reads 'candidates' through an unchecked cast, so the shape
            // guard applies to every strategy — not only where the rule keys are checked.
            Object candidates = descriptor.getArgument(ModelRouter.CANDIDATES_KEY);
            validateCandidatesShape(provider.getName(), candidates);
            Object candidateDescriptions =
                    descriptor.getArgument(ModelRouter.CANDIDATE_DESCRIPTIONS_KEY);
            if (candidateDescriptions != null && !(candidateDescriptions instanceof Map)) {
                throw new IllegalArgumentException(
                        String.format(
                                "Model router '%s' declares '%s' as %s; expected a map of"
                                        + " candidate name to description.",
                                provider.getName(),
                                ModelRouter.CANDIDATE_DESCRIPTIONS_KEY,
                                candidateDescriptions.getClass().getSimpleName()));
            }
            // The candidate rules (non-empty, no duplicates, default model is a candidate, String
            // descriptions): a descriptor that skipped the builder fails at plan construction
            // rather than per routed request on the TaskManager.
            RoutingCandidateValidator.validate(
                    subject,
                    (List<?>) candidates,
                    descriptor.getArgument(ModelRouter.DEFAULT_MODEL_KEY));
            if (escalation != null) {
                validateEscalation(subject, escalation, (List<?>) candidates, decisionModels);
            }
            if (candidateDescriptions != null) {
                @SuppressWarnings("unchecked")
                List<String> candidateNames = (List<String>) candidates;
                RoutingCandidateValidator.requireStringDescriptions(
                        subject, candidateNames, (Map<?, ?>) candidateDescriptions);
            }
            switch (strategy.getType()) {
                case LLM_JUDGE:
                    validateJudge(provider.getName(), strategy, chatModels);
                    break;
                case CUSTOM:
                    // Python declarations are checked by the Python plan compiler.
                    // Their executor paths cannot be resolved with Class.forName.
                    if (!(provider instanceof PythonResourceProvider)) {
                        validateCustomExecutor(provider.getName(), strategy);
                    }
                    break;
                case RULE_BASED:
                    validateRuleKeys(provider.getName(), strategy, candidates);
                    break;
                case DECISION_MODEL:
                    validateDecisionModel(
                            provider.getName(),
                            strategy,
                            decisionModels,
                            decisionConnections,
                            candidates,
                            descriptor);
                    break;
                default:
                    break;
            }
        }
    }

    /**
     * The escalation policy's static constraints: every tier is a candidate, every decision-model
     * signal names a registered decision model, every custom signal names a loadable {@link
     * QualitySignal} with a public {@code (Map)} or no-arg constructor, the two the gate can call.
     * The policy's own declaration rules ran just before, in {@link Escalation#validate(String)}.
     */
    @SuppressWarnings("unchecked")
    private static void validateEscalation(
            String subject,
            Escalation escalation,
            List<?> candidates,
            Map<String, ResourceProvider> decisionModels) {
        escalation.requireTiersAreCandidates(subject, (List<String>) candidates);
        for (Escalation.Signal signal : escalation.getSignals()) {
            if (Escalation.Signal.TYPE_DECISION_MODEL.equals(signal.getType())) {
                if (!decisionModels.containsKey(signal.decisionModel())) {
                    throw new IllegalArgumentException(
                            String.format(
                                    "%s escalation signal uses decision model '%s', but no"
                                            + " DECISION_MODEL resource with that name is"
                                            + " registered.",
                                    subject, signal.decisionModel()));
                }
            } else {
                Class<?> clazz;
                try {
                    clazz =
                            Class.forName(
                                    signal.signalClass(),
                                    false,
                                    Thread.currentThread().getContextClassLoader());
                } catch (ClassNotFoundException | LinkageError e) {
                    throw new IllegalArgumentException(
                            String.format(
                                    "%s escalation signal class '%s' cannot be loaded.",
                                    subject, signal.signalClass()),
                            e);
                }
                if (!QualitySignal.class.isAssignableFrom(clazz)) {
                    throw new IllegalArgumentException(
                            String.format(
                                    "%s escalation signal class '%s' does not implement"
                                            + " QualitySignal.",
                                    subject, signal.signalClass()));
                }
                if (!hasMapOrNoArgConstructor(clazz)) {
                    throw new IllegalArgumentException(
                            String.format(
                                    "%s escalation signal class '%s' must be a public class"
                                            + " with a (Map<String,Object>) or no-arg public"
                                            + " constructor.",
                                    subject, signal.signalClass()));
                }
            }
        }
    }

    private static boolean hasMapOrNoArgConstructor(Class<?> clazz) {
        int modifiers = clazz.getModifiers();
        // The gate creates the signal from another package, so the class itself has to be public
        // and concrete, not only its constructor.
        if (java.lang.reflect.Modifier.isAbstract(modifiers)
                || !java.lang.reflect.Modifier.isPublic(modifiers)) {
            return false;
        }
        try {
            clazz.getConstructor(Map.class);
            return true;
        } catch (NoSuchMethodException noMapCtor) {
            try {
                clazz.getConstructor();
                return true;
            } catch (NoSuchMethodException noArgCtor) {
                return false;
            }
        }
    }

    private static void validateDecisionModel(
            String routerName,
            RoutingStrategy strategy,
            Map<String, ResourceProvider> decisionModels,
            Map<String, ResourceProvider> decisionConnections,
            Object candidates,
            ResourceDescriptor descriptor) {
        String decisionModel =
                (String) strategy.getArguments().get(RoutingStrategy.ARG_DECISION_MODEL);
        ResourceProvider setupProvider = decisionModels.get(decisionModel);
        if (setupProvider == null) {
            throw new IllegalArgumentException(
                    String.format(
                            "Model router '%s' uses Strategies.decision with decision model '%s',"
                                    + " but no DECISION_MODEL resource with that name is"
                                    + " registered.",
                            routerName, decisionModel));
        }
        // The setup opens its named connection on first use; a typo there would fail every
        // routed request on the TaskManager, so an explicitly declared connection name is checked
        // here. A setup that declares none may resolve it from provider defaults (Python-backed
        // setups do), so absence is not an error.
        ResourceDescriptor setupDescriptor = descriptorOf(setupProvider);
        Object connection =
                setupDescriptor == null || setupDescriptor.getInitialArguments() == null
                        ? null
                        : setupDescriptor.getArgument("connection");
        if (connection != null && !(connection instanceof String)) {
            throw new IllegalArgumentException(
                    String.format(
                            "Decision model '%s' (router '%s') declares '%s' as its connection;"
                                    + " expected a connection name.",
                            decisionModel, routerName, connection));
        }
        if (connection instanceof String) {
            if (((String) connection).isBlank()) {
                throw new IllegalArgumentException(
                        String.format(
                                "Decision model '%s' (router '%s') declares a blank 'connection'.",
                                decisionModel, routerName));
            }
            if (!decisionConnections.containsKey(connection)) {
                throw new IllegalArgumentException(
                        String.format(
                                "Decision model '%s' (router '%s') names connection '%s', but no"
                                        + " DECISION_MODEL_CONNECTION resource with that name is"
                                        + " registered.",
                                decisionModel, routerName, connection));
            }
        }
        Object model =
                setupDescriptor == null || setupDescriptor.getInitialArguments() == null
                        ? null
                        : setupDescriptor.getArgument("model");
        if (model != null && (!(model instanceof String) || ((String) model).isBlank())) {
            throw new IllegalArgumentException(
                    String.format(
                            "Decision model '%s' (router '%s') declares a blank or non-String"
                                    + " 'model'.",
                            decisionModel, routerName));
        }
        // Same rule and message as the builder, applied here so a descriptor that skipped the
        // builder fails at plan construction rather than per routed request on the TaskManager.
        Object descriptions = descriptor.getArgument(ModelRouter.CANDIDATE_DESCRIPTIONS_KEY);
        List<String> names = new ArrayList<>();
        for (Object candidate : (List<?>) candidates) {
            names.add(String.valueOf(candidate));
        }
        RoutingCandidateValidator.requireDescriptionsForDecisionStrategy(
                String.format("Model router '%s'", routerName),
                strategy,
                names,
                descriptions == null ? Collections.emptyMap() : (Map<?, ?>) descriptions);
    }

    /**
     * Rule declarations are static constraints like the judge checks above: the fluent builder
     * rejects a bad one at build(), but a descriptor read back from a plan (deserialized or
     * hand-built) never went through the builder. Without this arm they would surface only per
     * record at request time, producing failed responses for matching requests. Rule shape, value
     * types and pattern validity were already enforced by the {@link RoutingStrategy} constructor
     * (regardless of the 'candidates' shape); the key-vs-candidate check here mirrors build().
     */
    /**
     * Fail here, not per record: the router resource's unchecked read would turn a mis-shaped
     * 'candidates' value into a raw ClassCastException when the router is resolved. A missing or
     * empty list is rejected next by {@link RoutingCandidateValidator}.
     */
    private static void validateCandidatesShape(String routerName, Object candidates) {
        if (candidates != null && !(candidates instanceof List)) {
            throw new IllegalArgumentException(
                    String.format(
                            "Model router '%s' declares '%s' as %s; expected a list of model"
                                    + " names.",
                            routerName,
                            ModelRouter.CANDIDATES_KEY,
                            candidates.getClass().getSimpleName()));
        }
    }

    private static void validateRuleKeys(
            String routerName, RoutingStrategy strategy, Object candidates) {
        Object rules = strategy.getArguments().get(RoutingStrategy.ARG_RULES);
        if (!(rules instanceof Map)) {
            return;
        }
        for (Object ruleKey : ((Map<?, ?>) rules).keySet()) {
            if (!((List<?>) candidates).contains(ruleKey)) {
                throw new IllegalArgumentException(
                        String.format(
                                "Model router '%s' has routing rule key '%s' which is not one of"
                                        + " the candidates %s.",
                                routerName, ruleKey, candidates));
            }
        }
    }

    private static void validateJudge(
            String routerName, RoutingStrategy strategy, Map<String, ResourceProvider> chatModels) {
        String judgeModel = (String) strategy.getArguments().get(RoutingStrategy.ARG_JUDGE_MODEL);
        ResourceProvider judgeProvider = chatModels.get(judgeModel);
        if (judgeProvider == null) {
            throw new IllegalArgumentException(
                    String.format(
                            "Model router '%s' uses Strategies.llm with judge model '%s', but no"
                                    + " CHAT_MODEL resource with that name is registered.",
                            routerName, judgeModel));
        }
        // The judge must be a plain chat model — nothing may rewrite the judge conversation.
        // Only descriptor-carried bindings are visible here; a setup that is not introspectable
        // at plan time surfaces its bindings on the judge's normal chat path. Both Java- and
        // Python-backed setups (declared with PythonResourceDescriptor) carry the
        // same 'prompt'/'tools'/'skills' arguments, so both descriptors are checked.
        ResourceDescriptor judgeDescriptor = descriptorOf(judgeProvider);
        if (judgeDescriptor == null || judgeDescriptor.getInitialArguments() == null) {
            return;
        }
        for (String binding : new String[] {"prompt", "tools", "skills", "skills_sources"}) {
            Object bound = judgeDescriptor.getArgument(binding);
            boolean present =
                    bound != null
                            && (!(bound instanceof java.util.Collection)
                                    || !((java.util.Collection<?>) bound).isEmpty());
            if (present) {
                throw new IllegalArgumentException(
                        String.format(
                                "Judge model '%s' (router '%s') has '%s' configured; Strategies.llm"
                                        + " requires a plain chat model (register the judge without"
                                        + " %s).",
                                judgeModel, routerName, binding, binding));
            }
        }
    }

    /** The declaration a resource provider was built from, when it carries one. */
    private static ResourceDescriptor descriptorOf(ResourceProvider provider) {
        if (provider instanceof JavaResourceProvider) {
            return ((JavaResourceProvider) provider).getDescriptor();
        }
        if (provider instanceof PythonResourceProvider) {
            return ((PythonResourceProvider) provider).getDescriptor();
        }
        return null;
    }

    private static void validateCustomExecutor(String routerName, RoutingStrategy strategy) {
        String executorClass = strategy.getExecutorClass();
        Class<?> clazz;
        try {
            // initialize=false: plan construction must not run user static initializers.
            clazz =
                    Class.forName(
                            executorClass, false, Thread.currentThread().getContextClassLoader());
        } catch (ClassNotFoundException | LinkageError absent) {
            throw new IllegalArgumentException(
                    String.format(
                            "Model router '%s' references custom routing executor '%s', which is"
                                    + " not on the classpath.",
                            routerName, executorClass),
                    absent);
        }
        if (!CustomRoutingExecutor.class.isAssignableFrom(clazz)) {
            throw new IllegalArgumentException(
                    String.format(
                            "Model router '%s' references custom routing executor '%s', which does"
                                    + " not implement CustomRoutingExecutor.",
                            routerName, executorClass));
        }
        boolean hasSupportedCtor;
        try {
            clazz.getConstructor(Map.class);
            hasSupportedCtor = true;
        } catch (NoSuchMethodException noMapCtor) {
            try {
                clazz.getConstructor();
                hasSupportedCtor = true;
            } catch (NoSuchMethodException noArgCtor) {
                hasSupportedCtor = false;
            }
        }
        if (!hasSupportedCtor) {
            throw new IllegalArgumentException(
                    String.format(
                            "Custom routing executor '%s' (router '%s') must expose a"
                                    + " (Map<String,Object>) or no-arg public constructor.",
                            executorClass, routerName));
        }
    }

    /**
     * Promote an api-layer {@link org.apache.flink.agents.api.function.Function} descriptor to its
     * plan-layer twin. Java parameter type strings are resolved to {@link Class} here; Python
     * descriptors pass through unchanged.
     */
    private static org.apache.flink.agents.plan.Function toPlanFunction(
            org.apache.flink.agents.api.function.Function f) throws Exception {
        if (f instanceof org.apache.flink.agents.api.function.JavaFunction) {
            org.apache.flink.agents.api.function.JavaFunction jf =
                    (org.apache.flink.agents.api.function.JavaFunction) f;
            Method method = JavaFunctionUtils.resolveMethod(jf);
            return new org.apache.flink.agents.plan.JavaFunction(
                    method.getDeclaringClass(), method.getName(), method.getParameterTypes());
        }
        if (f instanceof org.apache.flink.agents.api.function.PythonFunction) {
            org.apache.flink.agents.api.function.PythonFunction pf =
                    (org.apache.flink.agents.api.function.PythonFunction) f;
            return new org.apache.flink.agents.plan.PythonFunction(
                    pf.getModule(), pf.getQualName());
        }
        throw new IllegalStateException("Unknown api.function.Function: " + f);
    }

    /**
     * Promote an api-layer {@link org.apache.flink.agents.api.tools.FunctionTool} to a plan-layer
     * executable {@link FunctionTool} and register it under the YAML-declared resource name.
     */
    private void registerApiFunctionTool(
            String resourceName, org.apache.flink.agents.api.tools.FunctionTool apiTool)
            throws Exception {
        org.apache.flink.agents.api.function.Function func = apiTool.getFunc();
        if (func instanceof org.apache.flink.agents.api.function.JavaFunction) {
            org.apache.flink.agents.api.function.JavaFunction jf =
                    (org.apache.flink.agents.api.function.JavaFunction) func;
            Method method = JavaFunctionUtils.resolveMethod(jf);
            Map<String, ToolParameterInjection> injectedArgs =
                    mergeInjectedArgs(
                            FunctionTool.getInjectedArgs(method),
                            apiTool.getInjectedArgs(),
                            resourceName);
            ToolParameterInjectionValidator.validate(func, injectedArgs, resourceName);
            org.apache.flink.agents.plan.JavaFunction planFunc =
                    new org.apache.flink.agents.plan.JavaFunction(
                            method.getDeclaringClass(),
                            method.getName(),
                            method.getParameterTypes());
            FunctionTool tool = new FunctionTool(null, planFunc, injectedArgs);
            addResourceProvider(
                    JavaSerializableResourceProvider.createResourceProvider(
                            resourceName, TOOL, tool));
        } else if (func instanceof org.apache.flink.agents.api.function.PythonFunction) {
            org.apache.flink.agents.api.function.PythonFunction pf =
                    (org.apache.flink.agents.api.function.PythonFunction) func;
            org.apache.flink.agents.plan.PythonFunction planFunc =
                    new org.apache.flink.agents.plan.PythonFunction(
                            pf.getModule(), pf.getQualName());
            // Placeholder metadata: ResourceCache will replace it with introspected values from
            // the Python bridge via FunctionTool.setPythonResourceAdapter at first resolve.
            ToolMetadata metadata = new ToolMetadata(resourceName, "", "{}");
            FunctionTool tool = new FunctionTool(metadata, planFunc, apiTool.getInjectedArgs());
            addResourceProvider(
                    JavaSerializableResourceProvider.createResourceProvider(
                            resourceName, TOOL, tool));
        } else {
            throw new IllegalStateException(
                    "Unknown api.function.Function for tool '" + resourceName + "': " + func);
        }
    }

    private static Map<String, ToolParameterInjection> mergeInjectedArgs(
            Map<String, ToolParameterInjection> annotatedArgs,
            Map<String, ToolParameterInjection> declaredArgs,
            String resourceName) {
        Map<String, ToolParameterInjection> merged = new LinkedHashMap<>();
        if (annotatedArgs != null) {
            merged.putAll(annotatedArgs);
        }
        if (declaredArgs != null) {
            declaredArgs.forEach(
                    (name, injection) -> {
                        ToolParameterInjection existing = merged.get(name);
                        if (existing != null && !existing.equals(injection)) {
                            throw new IllegalArgumentException(
                                    "Tool '"
                                            + resourceName
                                            + "': injected_args conflict for parameter '"
                                            + name
                                            + "' between @ToolParam and descriptor.");
                        }
                        merged.put(name, injection);
                    });
        }
        return Map.copyOf(merged);
    }
}
