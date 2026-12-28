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

package org.apache.flink.agenticstreams.api.yaml;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.function.Function;
import org.apache.flink.agenticstreams.api.function.JavaFunction;
import org.apache.flink.agenticstreams.api.function.PythonFunction;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.subagent.InternalSubagentResourceDescriptorBuilder;
import org.apache.flink.agenticstreams.api.tools.FunctionTool;
import org.apache.flink.agenticstreams.api.yaml.spec.ActionSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.AgentActionRef;
import org.apache.flink.agenticstreams.api.yaml.spec.AgentSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.ChatModelSetupSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.DescriptorSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.HookBindingSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.HookSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.InternalSubagentSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.PackageSkillSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.PromptSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.SkillsSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.SubagentSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.ToolSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.UrlSkillSpec;
import org.apache.flink.agenticstreams.api.yaml.spec.YamlAgentsDocument;
import org.apache.flink.agenticstreams.api.yaml.spec.YamlMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** YAML loader entry points and helpers. */
@Internal
public final class YamlLoader {

    private YamlLoader() {}

    private static final ObjectMapper YAML_MAPPER = YamlMapper.create();

    /** Default Java parameter types for an action method: (Event, RunnerContext). */
    private static final List<String> JAVA_ACTION_PARAMETER_TYPES =
            Collections.unmodifiableList(
                    List.of(
                            "org.apache.flink.agenticstreams.api.Event",
                            "org.apache.flink.agenticstreams.api.context.RunnerContext"));

    /**
     * Resolve a YAML function reference into a pure-data {@link Function}.
     *
     * <p>{@code function} must be {@code <module-or-class>:<qualname>}. For {@link Language#PYTHON}
     * the right side is a qualified Python name (which may contain dots for class methods). For
     * {@link Language#JAVA} the left side is a class FQN and the right side is a method name; the
     * caller must pass {@code parameterTypes}.
     */
    public static Function resolveFunction(
            String name, String function, Language language, List<String> parameterTypes) {
        if (function == null) {
            throw new IllegalArgumentException(
                    "Action/tool '"
                            + name
                            + "': 'function' is required and must be of the form "
                            + "'<module-or-class>:<qualname>'.");
        }
        int firstColon = function.indexOf(':');
        int lastColon = function.lastIndexOf(':');
        if (firstColon <= 0 || firstColon != lastColon || lastColon == function.length() - 1) {
            String kind = language == Language.JAVA ? "java" : "python";
            throw new IllegalArgumentException(
                    "Action/tool '"
                            + name
                            + "': "
                            + kind
                            + " function '"
                            + function
                            + "' must be of the form '<module-or-class>:<qualname>' (e.g. "
                            + "'pkg.tools:add', 'pkg.tools:MyTools.add', 'com.example.X:method').");
        }
        String left = function.substring(0, firstColon);
        String right = function.substring(firstColon + 1);
        if (language == Language.JAVA) {
            return new JavaFunction(
                    left, right, parameterTypes == null ? Collections.emptyList() : parameterTypes);
        }
        return new PythonFunction(left, right);
    }

    /**
     * Build a {@link ResourceDescriptor} from a parsed {@link DescriptorSpec}, resolving the alias
     * and applying cross-language wrapping when {@code type: python}.
     *
     * <p>Python declarations name the actual Python implementation.
     */
    public static ResourceDescriptor buildDescriptor(
            DescriptorSpec spec, ResourceType resourceType) {
        Language language = spec.getType() == null ? Language.PYTHON : spec.getType();
        Map<String, Object> extras = new LinkedHashMap<>(spec.getExtras());

        if (language == Language.PYTHON) {
            if (!Set.of(
                            ResourceType.CHAT_MODEL,
                            ResourceType.CHAT_MODEL_CONNECTION,
                            ResourceType.DECISION_MODEL,
                            ResourceType.DECISION_MODEL_CONNECTION,
                            ResourceType.EMBEDDING_MODEL,
                            ResourceType.EMBEDDING_MODEL_CONNECTION,
                            ResourceType.VECTOR_STORE,
                            ResourceType.MEDIA_MODEL,
                            ResourceType.MEDIA_MODEL_CONNECTION,
                            ResourceType.RERANK_MODEL_CONNECTION,
                            ResourceType.RERANK_MODEL,
                            ResourceType.MCP_SERVER)
                    .contains(resourceType)) {
                throw new IllegalArgumentException(
                        "type='python' is not supported for " + resourceType.getValue());
            }
            String pythonFqn = Aliases.resolveClazz(spec.getClazz(), resourceType, Language.PYTHON);
            PythonResourceDescriptor.Builder builder =
                    PythonResourceDescriptor.Builder.newBuilder(pythonFqn);
            extras.forEach(builder::addInitialArgument);
            return builder.build();
        }
        String javaFqn = Aliases.resolveClazz(spec.getClazz(), resourceType, Language.JAVA);
        return new ResourceDescriptor(javaFqn, extras);
    }

    private static Hook buildHook(HookSpec hook) {
        return new Hook(
                resolveFunction(
                        hook.getName(),
                        hook.getFunction(),
                        hook.getType(),
                        hook.getParameterTypes()));
    }

    /** Build a {@link FunctionTool} from a parsed {@link ToolSpec}. */
    public static FunctionTool buildTool(ToolSpec spec) {
        Language language = spec.getType() == null ? Language.PYTHON : spec.getType();
        if (language == Language.JAVA && spec.getParameterTypes() == null) {
            throw new IllegalArgumentException(
                    "Tool '"
                            + spec.getName()
                            + "': java tools must declare 'parameter_types' in YAML.");
        }
        if (language != Language.JAVA && spec.getParameterTypes() != null) {
            throw new IllegalArgumentException(
                    "Tool '"
                            + spec.getName()
                            + "': 'parameter_types' is only valid for Java tools.");
        }
        Function fn =
                resolveFunction(
                        spec.getName(), spec.getFunction(), language, spec.getParameterTypes());
        return new FunctionTool(fn, spec.getInjectedArgs());
    }

    /** Build a {@link Prompt} from a parsed {@link PromptSpec}. */
    public static Prompt buildPrompt(PromptSpec spec) {
        if (spec.getText() != null && !spec.getText().isEmpty()) {
            return Prompt.fromText(spec.getText());
        }
        List<ChatMessage> messages =
                spec.getMessages().stream()
                        .map(
                                m ->
                                        m.getBlocks() != null
                                                ? new ChatMessage(m.getRole(), m.getBlocks())
                                                : new ChatMessage(m.getRole(), m.getContent()))
                        .collect(Collectors.toList());
        return Prompt.fromMessages(messages);
    }

    private static ResourceDescriptor buildSubagent(SubagentSpec spec, Map<String, Agent> agents) {
        if (spec.getExternal() != null) {
            return buildDescriptor(spec.getExternal(), ResourceType.AGENT);
        }
        InternalSubagentSpec internal = spec.getInternal();
        Agent child = agents.get(internal.getAgent());
        if (child == null) {
            throw new IllegalArgumentException(
                    "Sub-agent '"
                            + internal.getName()
                            + "' references unknown agent '"
                            + internal.getAgent()
                            + "'; the child must be declared in the same YAML file or already"
                            + " registered in this environment.");
        }
        InternalSubagentResourceDescriptorBuilder builder =
                new InternalSubagentResourceDescriptorBuilder()
                        .agent(child)
                        .description(internal.getDescription());
        if (internal.getInputSchema() != null) {
            try {
                builder.inputSchema(
                        new ObjectMapper().writeValueAsString(internal.getInputSchema()));
            } catch (IOException e) {
                throw new IllegalArgumentException(
                        "Invalid input schema for sub-agent '" + internal.getName() + "'", e);
            }
        }
        return builder.build();
    }

    /** Build a {@link Skills} resource from a parsed {@link SkillsSpec}. */
    public static Skills buildSkills(SkillsSpec spec) {
        List<SkillSourceSpec> sources = new ArrayList<>();
        for (String p : spec.getPaths()) {
            sources.add(new SkillSourceSpec("local", Map.of("path", p)));
        }
        for (String url : spec.getUrls()) {
            sources.addAll(Skills.fromUrl(url).getSources());
        }
        for (UrlSkillSpec urlSpec : spec.getUrlSources()) {
            Skills urlSkills;
            if (urlSpec.isAllowInsecureHttp()) {
                urlSkills =
                        urlSpec.getSha256() == null
                                ? Skills.fromUrlUnsafe(urlSpec.getUrl())
                                : Skills.fromUrlUnsafeWithSha256(
                                        urlSpec.getUrl(), urlSpec.getSha256());
            } else {
                urlSkills =
                        urlSpec.getSha256() == null
                                ? Skills.fromUrl(urlSpec.getUrl())
                                : Skills.fromUrlWithSha256(urlSpec.getUrl(), urlSpec.getSha256());
            }
            sources.addAll(urlSkills.getSources());
        }
        for (String r : spec.getClasspath()) {
            sources.add(new SkillSourceSpec("classpath", Map.of("resource", r)));
        }
        for (PackageSkillSpec pkg : spec.getPackageEntries()) {
            sources.add(
                    new SkillSourceSpec(
                            "package",
                            Map.of(
                                    "package",
                                    pkg.getPackageName(),
                                    "resource",
                                    pkg.getResource())));
        }
        return new Skills(sources);
    }

    /**
     * Output of {@link #buildAgents(Path)}. Holds in-file state without touching any environment.
     */
    public static final class LoadedFile {
        private final Map<String, Agent> agents;
        private final Map<ResourceType, Map<String, Object>> sharedResources;
        private final Map<String, ActionSpec> sharedActions;
        private final Map<String, AgentSpec> agentSpecs;

        LoadedFile(
                Map<String, Agent> agents,
                Map<ResourceType, Map<String, Object>> sharedResources,
                Map<String, ActionSpec> sharedActions,
                Map<String, AgentSpec> agentSpecs) {
            this.agents = agents;
            this.sharedResources = sharedResources;
            this.sharedActions = sharedActions;
            this.agentSpecs = agentSpecs;
        }

        public Map<String, Agent> getAgents() {
            return agents;
        }

        public Map<ResourceType, Map<String, Object>> getSharedResources() {
            return sharedResources;
        }

        public Map<String, ActionSpec> getSharedActions() {
            return sharedActions;
        }

        /** Package-private — used by {@code loadYaml(...)} when it lands. */
        Map<String, AgentSpec> getAgentSpecs() {
            return agentSpecs;
        }
    }

    /** Parse one YAML file and build the agents it declares. */
    public static LoadedFile buildAgents(Path path) {
        return buildAgents(path, Collections.emptyMap());
    }

    private static LoadedFile buildAgents(Path path, Map<String, Agent> registeredAgents) {
        YamlAgentsDocument doc;
        try {
            doc = YAML_MAPPER.readValue(Files.readString(path), YamlAgentsDocument.class);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read YAML " + path, e);
        }
        if (doc == null) {
            throw new IllegalArgumentException("YAML file " + path + " is empty");
        }

        Map<String, Agent> agents = new LinkedHashMap<>();
        Map<String, AgentSpec> agentSpecs = new LinkedHashMap<>();
        for (AgentSpec spec : doc.getAgents()) {
            if (agents.containsKey(spec.getName())) {
                throw new IllegalArgumentException(
                        "Duplicate agent name '" + spec.getName() + "' in " + path);
            }
            if (registeredAgents.containsKey(spec.getName())) {
                throw new IllegalArgumentException(
                        "Duplicate agent name '" + spec.getName() + "' (loading " + path + ")");
            }
            agentSpecs.put(spec.getName(), spec);
            agents.put(spec.getName(), buildAgent(spec));
        }

        Map<String, Agent> availableAgents = new LinkedHashMap<>(registeredAgents);
        availableAgents.putAll(agents);
        // Bind after all in-file Agents exist, including references to previously loaded Agents.
        for (AgentSpec spec : doc.getAgents()) {
            for (SubagentSpec subagent : spec.getSubagents()) {
                agents.get(spec.getName())
                        .addResource(
                                subagent.getName(),
                                ResourceType.AGENT,
                                buildSubagent(subagent, availableAgents));
            }
        }

        Map<ResourceType, Map<String, Object>> sharedResources = new EnumMap<>(ResourceType.class);
        for (ResourceType t : ResourceType.values()) {
            sharedResources.put(t, new LinkedHashMap<>());
        }

        addSharedDescriptors(
                sharedResources,
                ResourceType.CHAT_MODEL_CONNECTION,
                doc.getChatModelConnections(),
                path);
        addSharedDescriptors(
                sharedResources, ResourceType.CHAT_MODEL, doc.getChatModelSetups(), path);
        addSharedDescriptors(
                sharedResources,
                ResourceType.DECISION_MODEL_CONNECTION,
                doc.getDecisionModelConnections(),
                path);
        addSharedDescriptors(
                sharedResources, ResourceType.DECISION_MODEL, doc.getDecisionModelSetups(), path);
        addSharedDescriptors(
                sharedResources,
                ResourceType.EMBEDDING_MODEL_CONNECTION,
                doc.getEmbeddingModelConnections(),
                path);
        addSharedDescriptors(
                sharedResources, ResourceType.EMBEDDING_MODEL, doc.getEmbeddingModelSetups(), path);
        addSharedDescriptors(
                sharedResources, ResourceType.VECTOR_STORE, doc.getVectorStores(), path);
        addSharedDescriptors(
                sharedResources,
                ResourceType.MEDIA_MODEL_CONNECTION,
                doc.getMediaModelConnections(),
                path);
        addSharedDescriptors(
                sharedResources, ResourceType.MEDIA_MODEL, doc.getMediaModelSetups(), path);
        addSharedDescriptors(
                sharedResources,
                ResourceType.RERANK_MODEL_CONNECTION,
                doc.getRerankModelConnections(),
                path);
        addSharedDescriptors(
                sharedResources, ResourceType.RERANK_MODEL, doc.getRerankModelSetups(), path);
        addSharedDescriptors(sharedResources, ResourceType.MCP_SERVER, doc.getMcpServers(), path);
        addSharedDescriptors(
                sharedResources, ResourceType.MODEL_ROUTER, doc.getModelRouters(), path);
        addSharedDescriptors(sharedResources, ResourceType.AGENT, doc.getSubagents(), path);

        for (HookSpec hook : doc.getHooks()) {
            if (sharedResources.get(ResourceType.HOOK).put(hook.getName(), buildHook(hook))
                    != null) {
                throw new IllegalArgumentException(
                        "Duplicate shared hook name '" + hook.getName() + "' in " + path);
            }
        }
        for (ToolSpec t : doc.getTools()) {
            if (sharedResources.get(ResourceType.TOOL).put(t.getName(), buildTool(t)) != null) {
                throw new IllegalArgumentException(
                        "Duplicate shared tool name '" + t.getName() + "' in " + path);
            }
        }
        for (PromptSpec p : doc.getPrompts()) {
            if (sharedResources.get(ResourceType.PROMPT).put(p.getName(), buildPrompt(p)) != null) {
                throw new IllegalArgumentException(
                        "Duplicate shared prompt name '" + p.getName() + "' in " + path);
            }
        }
        for (SkillsSpec s : doc.getSkills()) {
            if (sharedResources.get(ResourceType.SKILLS).put(s.getName(), buildSkills(s)) != null) {
                throw new IllegalArgumentException(
                        "Duplicate shared skills name '" + s.getName() + "' in " + path);
            }
        }

        Map<String, ActionSpec> sharedActions = new LinkedHashMap<>();
        for (ActionSpec a : doc.getActions()) {
            if (sharedActions.containsKey(a.getName())) {
                throw new IllegalArgumentException(
                        "Duplicate shared action name '" + a.getName() + "' in " + path);
            }
            sharedActions.put(a.getName(), a);
        }

        return new LoadedFile(agents, sharedResources, sharedActions, agentSpecs);
    }

    /** Load one YAML file and register its agents and shared resources on the environment. */
    public static void loadYaml(AgentsExecutionEnvironment env, Path path) {
        loadYaml(env, List.of(path));
    }

    /**
     * Load multiple YAML files. Multiple calls accumulate. Duplicate names — both within a single
     * file (caught by {@link #buildAgents(Path)}) and across the current environment — raise {@link
     * IllegalArgumentException}. Files are loaded in order; child references may resolve Agents
     * registered by earlier files or calls. A registration conflict leaves the failing file's
     * resources and agents unregistered.
     */
    public static void loadYaml(AgentsExecutionEnvironment env, List<Path> paths) {
        for (Path path : paths) {
            LoadedFile loaded = buildAgents(path, env.getAgents());

            for (Map.Entry<String, Agent> entry : loaded.getAgents().entrySet()) {
                AgentSpec spec = loaded.getAgentSpecs().get(entry.getKey());
                List<ActionSpec> orderedActions = new ArrayList<>();
                for (AgentActionRef ref : spec.getActions()) {
                    ActionSpec actionSpec = ref.getSpec();
                    if (ref.isReference()) {
                        actionSpec = loaded.getSharedActions().get(ref.getReference());
                        if (actionSpec == null) {
                            throw new IllegalArgumentException(
                                    "Agent '"
                                            + entry.getKey()
                                            + "' references shared action '"
                                            + ref.getReference()
                                            + "' in "
                                            + path
                                            + ", but no shared action with that name is defined at"
                                            + " the file level.");
                        }
                    }
                    orderedActions.add(actionSpec);
                }

                entry.getValue().getActions().clear();
                for (ActionSpec actionSpec : orderedActions) {
                    addActionToAgent(entry.getValue(), actionSpec);
                }
            }

            validateSharedResourceNames(loaded.getSharedResources(), env.getResources());
            for (Map.Entry<ResourceType, Map<String, Object>> e :
                    loaded.getSharedResources().entrySet()) {
                for (Map.Entry<String, Object> r : e.getValue().entrySet()) {
                    env.addResource(r.getKey(), e.getKey(), r.getValue());
                }
            }
            env.getAgents().putAll(loaded.getAgents());
        }
    }

    private static void validateSharedResourceNames(
            Map<ResourceType, Map<String, Object>> sharedResources,
            Map<ResourceType, Map<String, Object>> registeredResources) {
        for (Map.Entry<ResourceType, Map<String, Object>> entry : sharedResources.entrySet()) {
            ResourceType type = entry.getKey();
            for (String name : entry.getValue().keySet()) {
                if (registeredResources.get(type).containsKey(name)) {
                    throw new IllegalArgumentException(
                            String.format("%s %s already defined.", type, name));
                }
                Agent.checkNoChatModelRouterNameClash(name, type, registeredResources);
                // addResource would catch a clash within this file only after registering
                // the resources before it.
                Agent.checkNoChatModelRouterNameClash(name, type, sharedResources);
            }
        }
    }

    private static void addSharedDescriptors(
            Map<ResourceType, Map<String, Object>> sharedResources,
            ResourceType type,
            List<? extends DescriptorSpec> specs,
            Path path) {
        Map<String, Object> bucket = sharedResources.get(type);
        for (DescriptorSpec s : specs) {
            if (bucket.put(s.getName(), buildDescriptor(s, type)) != null) {
                throw new IllegalArgumentException(
                        "Duplicate shared resource name '" + s.getName() + "' in " + path);
            }
        }
    }

    private static Agent buildAgent(AgentSpec spec) {
        Agent agent = new Agent();
        addAgentDescriptors(
                agent, ResourceType.CHAT_MODEL_CONNECTION, spec.getChatModelConnections());
        addAgentDescriptors(agent, ResourceType.CHAT_MODEL, spec.getChatModelSetups());
        for (ChatModelSetupSpec setup : spec.getChatModelSetups()) {
            HookTarget target = HookTarget.chatModels(List.of(setup.getName()));
            agent.addHooks(target, ChatHookPoint.PRE_CHAT, setup.getPreHooks());
            agent.addHooks(target, ChatHookPoint.POST_CHAT, setup.getPostHooks());
        }
        for (HookSpec hook : spec.getHooks()) {
            agent.addResource(hook.getName(), ResourceType.HOOK, buildHook(hook));
        }
        addAgentDescriptors(
                agent, ResourceType.DECISION_MODEL_CONNECTION, spec.getDecisionModelConnections());
        addAgentDescriptors(agent, ResourceType.DECISION_MODEL, spec.getDecisionModelSetups());
        addAgentDescriptors(
                agent,
                ResourceType.EMBEDDING_MODEL_CONNECTION,
                spec.getEmbeddingModelConnections());
        addAgentDescriptors(agent, ResourceType.EMBEDDING_MODEL, spec.getEmbeddingModelSetups());
        addAgentDescriptors(agent, ResourceType.VECTOR_STORE, spec.getVectorStores());
        addAgentDescriptors(
                agent, ResourceType.MEDIA_MODEL_CONNECTION, spec.getMediaModelConnections());
        addAgentDescriptors(agent, ResourceType.MEDIA_MODEL, spec.getMediaModelSetups());
        addAgentDescriptors(
                agent, ResourceType.RERANK_MODEL_CONNECTION, spec.getRerankModelConnections());
        addAgentDescriptors(agent, ResourceType.RERANK_MODEL, spec.getRerankModelSetups());
        addAgentDescriptors(agent, ResourceType.MCP_SERVER, spec.getMcpServers());
        addAgentDescriptors(agent, ResourceType.MODEL_ROUTER, spec.getModelRouters());

        for (ToolSpec tool : spec.getTools()) {
            agent.addResource(tool.getName(), ResourceType.TOOL, buildTool(tool));
            HookTarget target = HookTarget.tools(List.of(tool.getName()));
            agent.addHooks(target, ToolHookPoint.PRE_CALL, tool.getPreHooks());
            agent.addHooks(target, ToolHookPoint.POST_CALL, tool.getPostHooks());
        }
        for (HookBindingSpec binding : spec.getHookBindings()) {
            agent.addHookBinding(binding.toHookBinding());
        }
        for (PromptSpec p : spec.getPrompts()) {
            agent.addResource(p.getName(), ResourceType.PROMPT, buildPrompt(p));
        }
        for (SkillsSpec s : spec.getSkills()) {
            agent.addResource(s.getName(), ResourceType.SKILLS, buildSkills(s));
        }
        for (AgentActionRef ref : spec.getActions()) {
            if (ref.isReference()) {
                continue; // resolved later in loadYaml
            }
            addActionToAgent(agent, ref.getSpec());
        }
        return agent;
    }

    private static void addAgentDescriptors(
            Agent agent, ResourceType type, List<? extends DescriptorSpec> specs) {
        for (DescriptorSpec s : specs) {
            agent.addResource(s.getName(), type, buildDescriptor(s, type));
        }
    }

    /**
     * Resolve an ActionSpec's function reference. Java actions always use the standard {@code
     * (Event, RunnerContext)} parameter types — ActionSpec has no {@code parameter_types} field
     * because action method signatures are fixed by the framework.
     */
    static Function resolveActionFunction(ActionSpec action) {
        Language language = action.getType() == null ? Language.PYTHON : action.getType();
        List<String> paramTypes = language == Language.JAVA ? JAVA_ACTION_PARAMETER_TYPES : null;
        return resolveFunction(action.getName(), action.getFunction(), language, paramTypes);
    }

    /**
     * Registers an action, replacing trigger conditions that exactly match built-in event aliases
     * while leaving expression conditions unchanged.
     */
    static void addActionToAgent(Agent agent, ActionSpec action) {
        Function fn = resolveActionFunction(action);
        String[] triggerConditions =
                action.getTriggerConditions().stream()
                        .map(Aliases::resolveEventType)
                        .toArray(String[]::new);
        Map<String, Object> config = action.getConfig();
        agent.addAction(action.getName(), triggerConditions, fn, config);
    }
}
