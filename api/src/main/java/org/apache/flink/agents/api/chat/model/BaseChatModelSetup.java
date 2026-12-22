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

package org.apache.flink.agents.api.chat.model;

import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.apache.flink.agents.api.skills.Skills;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.util.Preconditions;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Stable(since = ApiVersions.V1_0_0)
public abstract class BaseChatModelSetup extends Resource {

    // Providers reject these parameters on a request that defines no tools.
    private static final Set<String> TOOL_ONLY_PARAMS =
            Set.of("tool_choice", "tool_choice_option", "parallel_tool_calls");

    private static final String SKILLS_SOURCES_ARGUMENT = "skills_sources";

    protected final String connectionName;
    protected String model;
    protected Object prompt;
    protected final List<String> toolNames = new ArrayList<>();

    @Experimental(since = ApiVersions.V1_0_0)
    protected final List<String> subagentNames;

    @Nullable protected List<String> skills;
    @Internal @Nullable protected String skillDiscoveryPrompt;
    protected List<String> allowedCommands;
    protected List<String> allowedScriptDirs;

    @Experimental(since = ApiVersions.V1_0_0)
    protected StructuredOutputStrategy structuredOutputStrategy;

    @Internal @Nullable protected BaseChatModelConnection connection;
    protected final List<Tool> tools = new ArrayList<>();
    private final List<SkillSourceSpec> skillsSources;
    private final BaseChatModelSetupConfiguration setupConfiguration;

    // TODO: Remove this constructor and its model checks once all setups use parsed configurations.
    @Internal
    public BaseChatModelSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(descriptor, resourceContext, extractCommonConfiguration(descriptor));
        Object value = descriptor.getInitialArguments().get("model");
        if (value != null && !(value instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        this.model = (String) value;
        if (model != null && model.isBlank()) {
            throw new IllegalArgumentException("Chat model setup model must not be blank.");
        }
    }

    // TODO: Remove both extractCommonConfiguration helpers and COMMON_OPTIONS once the legacy
    // constructor and PythonChatModelSetup no longer need to parse just the shared options.
    /** Parse shared options without interpreting the provider's model declaration. */
    @Internal
    protected static BaseChatModelSetupConfiguration extractCommonConfiguration(
            ResourceDescriptor descriptor) {
        return BaseChatModelSetupConfiguration.extractCommonConfiguration(
                descriptor.getInitialArguments());
    }

    /** Exclude the internal ReActAgent marker from strict provider option parsing. */
    @Experimental(since = ApiVersions.V1_0_0)
    protected static Map<String, Object> configurationArguments(ResourceDescriptor descriptor) {
        Map<String, Object> arguments = descriptor.getInitialArguments();
        if (!arguments.containsKey(SKILLS_SOURCES_ARGUMENT)) {
            return arguments;
        }
        Map<String, Object> options = new HashMap<>(arguments);
        options.remove(SKILLS_SOURCES_ARGUMENT);
        return options;
    }

    /** Initialize common setup state from an already parsed provider configuration. */
    protected BaseChatModelSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            BaseChatModelSetupConfiguration configuration) {
        this.setupConfiguration = configuration;
        this.resourceContext = resourceContext;
        this.skillsSources = toSkillSourceSpecs(descriptor.getArgument(SKILLS_SOURCES_ARGUMENT));
        this.connectionName = configuration.get(BaseChatModelSetupConfiguration.CONNECTION);
        this.prompt = configuration.get(BaseChatModelSetupConfiguration.PROMPT);
        this.toolNames.addAll(configuration.get(BaseChatModelSetupConfiguration.TOOLS));
        this.subagentNames =
                new ArrayList<>(configuration.get(BaseChatModelSetupConfiguration.SUBAGENTS));
        this.skills = configuration.get(BaseChatModelSetupConfiguration.SKILLS);
        this.allowedCommands =
                new ArrayList<>(
                        configuration.get(BaseChatModelSetupConfiguration.ALLOWED_COMMANDS));
        this.allowedScriptDirs =
                new ArrayList<>(
                        configuration.get(BaseChatModelSetupConfiguration.ALLOWED_SCRIPT_DIRS));
        this.structuredOutputStrategy =
                configuration.get(BaseChatModelSetupConfiguration.STRUCTURED_OUTPUT_STRATEGY);
    }

    /**
     * Trigger construction for resource objects.
     *
     * <p>Currently, in cross-language invocation scenarios, constructing resource object within an
     * async thread may encounter issues. We resolved this issue by moving the construction of the
     * resources object out of the method to be async executed and invoking it in the main thread.
     */
    @Override
    public void open() throws Exception {
        this.connection =
                (BaseChatModelConnection)
                        this.resourceContext.getResource(
                                this.connectionName, ResourceType.CHAT_MODEL_CONNECTION);
        if (this.prompt != null && this.prompt instanceof String) {
            this.prompt =
                    this.resourceContext.getResource((String) this.prompt, ResourceType.PROMPT);
        }

        // Resolve the skills_sources marker (plan-time source declarations) into skill names and
        // merge them with the descriptor's explicit "skills" list. See resolveSkillsFromSources.
        resolveSkillsFromSources();

        if (this.skills != null) {
            this.skillDiscoveryPrompt =
                    nullIfEmpty(this.resourceContext.generateAvailableSkillsPrompt(this.skills));
            if (!this.toolNames.contains(Skills.LOAD_SKILL_TOOL)) {
                this.toolNames.add(Skills.LOAD_SKILL_TOOL);
            }
        }
        Set<String> callableNames = new LinkedHashSet<>();
        for (String name : this.toolNames) {
            Preconditions.checkState(callableNames.add(name), "Duplicate callable name: %s", name);
            this.tools.add((Tool) this.resourceContext.getResource(name, ResourceType.TOOL));
        }
        for (String name : this.subagentNames) {
            Tool tool = this.resourceContext.getSubagentTool(name);
            Preconditions.checkState(
                    callableNames.add(tool.getName()),
                    "Duplicate callable name: %s",
                    tool.getName());
            this.tools.add(tool);
            this.toolNames.add(tool.getName());
        }
    }

    @Nullable
    private static String nullIfEmpty(@Nullable String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /**
     * Resolve the {@code skills_sources} descriptor marker into concrete skill names and merge them
     * into {@link #skills}: the descriptor's explicit names come first, resolved names are
     * appended, and duplicates collapse while preserving order.
     *
     * <p>Separate from {@link #open()} because a cross-language wrapper overrides {@code open()} to
     * delegate to the other language, so the base implementation never runs for that instance and
     * its own {@code skills} field would stay at its construction-time value. The wrapper shares
     * this setup's {@link ResourceContext}, so resolving here yields the same list the delegated
     * setup computed — with no bridge round trip.
     */
    @Internal
    protected void resolveSkillsFromSources() throws Exception {
        if (skillsSources.isEmpty()) {
            return;
        }
        List<String> resolved = this.resourceContext.resolveSkillNamesForSources(skillsSources);
        Set<String> merged = new LinkedHashSet<>();
        if (this.skills != null) {
            merged.addAll(this.skills);
        }
        merged.addAll(resolved);
        this.skills = new ArrayList<>(merged);
    }

    /** A plan JSON round trip turns the descriptor's SkillSourceSpec entries into maps. */
    @Internal
    public static List<SkillSourceSpec> toSkillSourceSpecs(@Nullable Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List)) {
            throw new IllegalArgumentException("skills_sources: expected a list");
        }
        List<SkillSourceSpec> specs = new ArrayList<>();
        for (Object entry : (List<?>) raw) {
            if (entry instanceof SkillSourceSpec) {
                specs.add((SkillSourceSpec) entry);
                continue;
            }
            String location = "skills_sources[" + specs.size() + "]";
            if (!(entry instanceof Map)) {
                throw new IllegalArgumentException(location + ": expected a skill source");
            }
            Map<?, ?> source = (Map<?, ?>) entry;
            Object scheme = source.get("scheme");
            if (!(scheme instanceof String)) {
                throw new IllegalArgumentException(location + ".scheme: expected a string");
            }
            Object params = source.containsKey("params") ? source.get("params") : Map.of();
            if (!(params instanceof Map)) {
                throw new IllegalArgumentException(location + ".params: expected a map");
            }
            Map<String, String> values = new HashMap<>();
            for (Map.Entry<?, ?> param : ((Map<?, ?>) params).entrySet()) {
                if (!(param.getKey() instanceof String) || !(param.getValue() instanceof String)) {
                    throw new IllegalArgumentException(location + ".params: expected strings");
                }
                values.put((String) param.getKey(), (String) param.getValue());
            }
            specs.add(new SkillSourceSpec((String) scheme, values));
        }
        return specs;
    }

    /** Return a fresh map of effective setup parameters for the connection. */
    public Map<String, Object> getParameters() {
        return setupConfiguration.modelParameters();
    }

    /**
     * Record token usage metrics for the given model on the provided metric group.
     *
     * @param metricGroup the non-null metric group captured when the request was initiated
     * @param modelName the name of the model used
     * @param promptTokens the number of prompt tokens
     * @param completionTokens the number of completion tokens
     */
    @Internal
    public void recordTokenMetrics(
            FlinkAgentsMetricGroup metricGroup,
            String modelName,
            long promptTokens,
            long completionTokens) {
        FlinkAgentsMetricGroup modelGroup =
                Preconditions.checkNotNull(metricGroup, "Metric group must not be null.")
                        .getSubGroup("model", modelName);
        modelGroup.getCounter("promptTokens").inc(promptTokens);
        modelGroup.getCounter("completionTokens").inc(completionTokens);
    }

    /**
     * The setup's request-shaping step, shared by {@link #chat} and by the model-routing judge
     * (which must route on exactly what the selected model will receive): renders the bound {@link
     * Prompt} (if any) with the prompt args and prepends it to the non-empty conversation messages,
     * then injects the skill-discovery prompt (if any). Returns the input unchanged when neither is
     * configured.
     */
    @Internal
    public List<ChatMessage> prepareRequestMessages(
            List<ChatMessage> messages, Map<String, Object> promptArgs) {
        // Format input messages if set prompt. Read via the accessor so subclasses that override
        // getPrompt() are honored — the same contract the routing layer inspects.
        Object boundPrompt = getPrompt();
        if (boundPrompt != null) {
            Preconditions.checkState(
                    boundPrompt instanceof Prompt,
                    "Prompt is not initialized. Ensure open() is called before chat().");
            Prompt prompt = (Prompt) boundPrompt;
            Map<String, String> stringified = new HashMap<>();
            if (promptArgs != null) {
                for (Map.Entry<String, Object> entry : promptArgs.entrySet()) {
                    stringified.put(
                            entry.getKey(),
                            entry.getValue() != null ? entry.getValue().toString() : "");
                }
            }

            // A text prompt becomes a SYSTEM message, as in Python. Append meaningful messages;
            // any block counts, so image-only messages survive.
            List<ChatMessage> promptMessages = prompt.formatMessages(stringified);
            for (ChatMessage message : messages) {
                if (!message.getBlocks().isEmpty() || message.getRole() == MessageRole.ASSISTANT) {
                    promptMessages.add(message);
                }
            }
            messages = promptMessages;
        }

        if (this.skillDiscoveryPrompt != null) {
            // Right after the first system message, or at the head when there is none.
            int idx = ChatMessage.findFirstSystemMessage(messages) + 1;
            List<ChatMessage> mutated = new ArrayList<>(messages);
            mutated.add(idx, new ChatMessage(MessageRole.SYSTEM, this.skillDiscoveryPrompt));
            messages = mutated;
        }
        return messages;
    }

    public ChatResult chat(
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            Map<String, Object> modelParams) {
        Preconditions.checkNotNull(
                connection,
                "Connection is not initialized. Ensure open() is called before chat().");
        return chat(prepareRequestMessages(messages, promptArgs), tools, modelParams, null);
    }

    /**
     * Sends the messages and tools exactly as given: the bound prompt, the skill-discovery message
     * and the bound tools are not added.
     *
     * <p>When {@code tools} is empty, the parameters sent to the connection omit {@code
     * tool_choice}, {@code tool_choice_option} and {@code parallel_tool_calls}, at the top level
     * and inside a nested {@code additional_kwargs} map.
     *
     * <p>For providers declaring request options, pass overrides directly. The setup validates
     * supplied options before merging them. An explicit null replaces a nullable option for this
     * call. The {@code additional_kwargs} map is accepted only at setup initialization.
     *
     * @param messages the messages to send
     * @param tools the tools to bind to the request
     * @param modelParams parameters for this call, merged over {@link #getParameters()}, may be
     *     null
     * @param outputSchema the schema the provider applies natively, or null for an unconstrained
     *     request
     * @return the connection's result for this request
     * @throws NullPointerException if {@link #open()} has not bound the connection yet
     */
    @Internal
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            @Nullable Map<String, Object> modelParams,
            @Nullable Object outputSchema) {
        Preconditions.checkNotNull(
                connection,
                "Connection is not initialized. Ensure open() is called before chat().");
        Map<String, Object> params = getParameters();
        if (modelParams != null && !modelParams.isEmpty()) {
            params.putAll(setupConfiguration.parseParameters(modelParams));
        }
        if (tools.isEmpty()) {
            params = withoutToolOnlyParams(params);
        }
        if (outputSchema == null) {
            return connection.chat(messages, tools, params);
        }
        return connection.chat(messages, tools, params, outputSchema);
    }

    private static Map<String, Object> withoutToolOnlyParams(Map<String, Object> params) {
        Map<String, Object> stripped = new HashMap<>(params);
        stripped.keySet().removeAll(TOOL_ONLY_PARAMS);
        // TODO: Drop nested filtering once all setups pass flat parameters to the connection.
        String key = BaseChatModelSetupConfiguration.ADDITIONAL_KWARGS.getKey();
        Object nested = stripped.get(key);
        if (nested instanceof Map) {
            Map<Object, Object> nestedCopy = new HashMap<>((Map<?, ?>) nested);
            nestedCopy.keySet().removeAll(TOOL_ONLY_PARAMS);
            stripped.put(key, nestedCopy);
        }
        return stripped;
    }

    /**
     * Whether {@code outputSchema} should travel through the provider's native structured output on
     * a call issued through {@link #chat(List, List, Map, Object)} with no tools, rather than be
     * described to the model in the prompt.
     *
     * <p>Framework-facing: public because the caller lives in another package. A user configures
     * the outcome through the {@link StructuredOutputStrategy} instead of calling this.
     *
     * <p>The connection is asked about a request carrying this schema, no tools, and the parameters
     * {@link #getParameters()} returns, without the tool-only parameters that a schema-carrying
     * request with no tools omits. Per-call parameters passed to {@link #chat(List, List, Map,
     * Object)} are not seen here, so a caller that adds parameters affecting feasibility must not
     * rely on this answer.
     *
     * <p>A true answer is not a promise that the call succeeds: a connection may still raise once
     * its native branch applies the schema, for example on a conflicting caller-supplied response
     * format.
     *
     * <p>A setup that binds no connection, such as one that overrides {@link #open()} and {@link
     * #chat(List, Map, Map)} to answer by itself, overrides this method.
     *
     * @param outputSchema the schema the call would carry, or null for an unconstrained call
     * @return true if the schema should be applied natively; false for a null schema
     * @throws NullPointerException if the schema is non-null and {@link #open()} has not bound the
     *     connection
     * @throws IllegalArgumentException if the strategy is {@link StructuredOutputStrategy#NATIVE}
     *     and the connection cannot apply this schema to such a request
     */
    @Internal
    public boolean willApplyNativeStructuredOutput(@Nullable Object outputSchema) {
        if (outputSchema == null) {
            return false;
        }
        Preconditions.checkNotNull(
                connection,
                "Connection is not initialized. Ensure open() binds the connection, or override"
                        + " willApplyNativeStructuredOutput() in a setup that has none.");
        NativeStructuredOutputSupport support =
                connection.supportsNativeStructuredOutput(
                        outputSchema, List.of(), withoutToolOnlyParams(getParameters()));
        if (support == NativeStructuredOutputSupport.INFEASIBLE
                && structuredOutputStrategy == StructuredOutputStrategy.NATIVE) {
            throw new IllegalArgumentException(
                    String.format(
                            "Structured output strategy NATIVE was requested, but %s cannot apply"
                                    + " the output schema %s natively. Use AUTO or PROMPT to"
                                    + " describe the schema in the prompt instead, or supply a"
                                    + " schema this connection can translate.",
                            connection.getClass().getName(), describeSchema(outputSchema)));
        }
        return structuredOutputStrategy.resolvesToNative(support);
    }

    private static String describeSchema(Object outputSchema) {
        if (outputSchema instanceof Class) {
            return ((Class<?>) outputSchema).getName();
        }
        if (outputSchema instanceof OutputSchema) {
            // The wrapper's toString names no schema.
            return String.valueOf(((OutputSchema) outputSchema).getSchema());
        }
        return outputSchema.getClass().getName();
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.CHAT_MODEL;
    }

    @VisibleForTesting
    public String getConnectionName() {
        return this.connectionName;
    }

    /** Returns the configured model or deployment identifier used by this setup. */
    public String getModel() {
        return model;
    }

    @VisibleForTesting
    public Object getPrompt() {
        return prompt;
    }

    /** Returns the tool names exposed by this initialized setup, including sub-agent calls. */
    public List<String> getToolNames() {
        return toolNames;
    }

    /** Names of the {@code AGENT} resources this setup declares as delegable. */
    @Experimental(since = ApiVersions.V1_0_0)
    public List<String> getSubagentNames() {
        return subagentNames;
    }

    @VisibleForTesting
    public List<Tool> getTools() {
        return tools;
    }

    @Nullable
    public List<String> getSkills() {
        return skills;
    }

    @Nullable
    @Internal
    public String getSkillDiscoveryPrompt() {
        return skillDiscoveryPrompt;
    }

    public List<String> getAllowedCommands() {
        return allowedCommands;
    }

    public List<String> getAllowedScriptDirs() {
        return allowedScriptDirs;
    }

    /**
     * The configured intent about how an output schema should be applied, defaulting to {@link
     * StructuredOutputStrategy#AUTO}. {@link
     * StructuredOutputStrategy#resolvesToNative(NativeStructuredOutputSupport)} combines this
     * policy with the connection's support for the request.
     *
     * @return the structured output strategy
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public StructuredOutputStrategy getStructuredOutputStrategy() {
        return structuredOutputStrategy;
    }
}
