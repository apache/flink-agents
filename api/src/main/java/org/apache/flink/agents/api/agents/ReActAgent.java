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

package org.apache.flink.agents.api.agents;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.lang3.ClassUtils;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.EventType;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.annotation.Action;
import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.chat.model.routing.Escalation;
import org.apache.flink.agents.api.chat.model.routing.ModelRouter;
import org.apache.flink.agents.api.chat.model.routing.RoutingCandidateValidator;
import org.apache.flink.agents.api.chat.model.routing.RoutingStrategy;
import org.apache.flink.agents.api.chat.model.routing.RoutingStrategyType;
import org.apache.flink.agents.api.chat.model.routing.Strategies;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.apache.flink.agents.api.skills.Skills;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.types.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;

/**
 * Built-in ReAct Agent implementation based on the function call ability of llm.
 *
 * <p>When an output schema is given, the agent adds a system instruction describing it. If the chat
 * model applies the schema natively, the instruction describes the schema's fields without
 * requiring JSON, and the schema is applied on the final conversion. Otherwise it asks for a JSON
 * response matching the schema.
 */
@Stable(since = ApiVersions.V1_0_0)
public class ReActAgent extends Agent {
    private static final Logger LOG = LoggerFactory.getLogger(ReActAgent.class);

    private static final String DEFAULT_CHAT_MODEL = "_default_chat_model";
    private static final String DEFAULT_MODEL_ROUTER = "_default_model_router";
    private static final String DEFAULT_SCHEMA_PROMPT = "_default_schema_prompt";
    private static final String DEFAULT_NATIVE_SCHEMA_PROMPT = "_default_native_schema_prompt";
    private static final String DEFAULT_USER_PROMPT = "_default_user_prompt";

    // Kept byte-identical to the Python _NATIVE_SCHEMA_PROMPT_PREFIX.
    private static final String NATIVE_SCHEMA_PROMPT_PREFIX =
            "The final response must include the information for every required field of the"
                    + " following schema. It does not need to be in JSON format. Schema: ";

    private static final String SKILLS_ARGUMENT = "skills";
    private static final String SKILLS_SOURCES_ARGUMENT = "skills_sources";
    private static final String SKILLS_RESOURCE_NAME = "_react_agent_skills";
    private static final String USE_MODEL_ROUTER = "use_model_router";
    private static final String ROUTER_SKILL_BINDINGS_CONFIG_KEY = "_router_skill_bindings";

    private static final Set<String> RESERVED_MODEL_NAMES =
            Set.of(DEFAULT_CHAT_MODEL, DEFAULT_MODEL_ROUTER);
    private static final Set<String> JAVA_ROUTER_TARGETS =
            Set.of(
                    ResourceName.ModelRouter.MODEL_ROUTER,
                    "org.apache.flink.agents.plan.routing.ModelRouter",
                    ModelRouter.class.getName());
    private static final Set<String> PYTHON_ROUTER_TARGETS =
            Set.of(
                    ":" + ResourceName.ModelRouter.Python.MODEL_ROUTER,
                    "flink_agents.plan.routing.model_router:ModelRouter",
                    "flink_agents.api.chat_models.routing:ModelRouter");

    /**
     * Action config flag recording that this agent registered {@link #DEFAULT_USER_PROMPT}, as
     * {@code output_schema} does for {@link #DEFAULT_SCHEMA_PROMPT}. A sub-agent's resource lookup
     * falls back to the root agent's resources, so {@link #startAction} looks up a built-in prompt
     * only when the running scope's own action config declares it; otherwise an unconfigured child
     * would pick up a parent ReActAgent's prompt under the same name.
     */
    private static final String HAS_USER_PROMPT = "has_user_prompt";

    private static final ObjectMapper mapper = new ObjectMapper();

    /** Writes lowercase hex digits in escapes, as Python's {@code json.dumps} does. */
    private static final ObjectMapper ROW_SCHEMA_MAPPER =
            new ObjectMapper(
                    JsonFactory.builder().disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE).build());

    /** Creates a builder with a non-null chat model descriptor, which is never modified. */
    public static Builder builder(ResourceDescriptor chatModel) {
        return new Builder(Objects.requireNonNull(chatModel, "chatModel"), null);
    }

    /** Creates a builder with a non-null model router descriptor, which is never modified. */
    @Experimental(since = ApiVersions.V1_0_0)
    public static Builder builderWithModelRouter(ResourceDescriptor modelRouter) {
        return new Builder(null, Objects.requireNonNull(modelRouter, "modelRouter"));
    }

    private ReActAgent(Builder builder) {
        ResourceDescriptor chatModel = builder.chatModel;
        ResourceDescriptor modelRouter = builder.modelRouter;
        List<String> skillNames = builder.skillNames;
        Skills skills = builder.skills;
        Prompt prompt = builder.prompt;
        Object outputSchema = builder.outputSchema;
        Map<String, Object> actionConfig = new HashMap<>();

        if (modelRouter == null) {
            Objects.requireNonNull(chatModel, "chatModel");
            if (isRouterDescriptor(chatModel)) {
                throw new IllegalArgumentException(
                        "chatModel received a ModelRouter descriptor; configure it via"
                                + " ReActAgent.builderWithModelRouter(...) instead.");
            }
            ResourceDescriptor configured = withSkills(chatModel, skillNames);
            configured = withSkillsSources(configured, skills);
            this.addResource(DEFAULT_CHAT_MODEL, ResourceType.CHAT_MODEL, configured);
        } else {
            validateModelRouterDescriptor(modelRouter);
            this.addResource(DEFAULT_MODEL_ROUTER, ResourceType.MODEL_ROUTER, modelRouter);
            actionConfig.put(USE_MODEL_ROUTER, true);

            List<String> normalizedSkillNames =
                    skillNames == null || skillNames.isEmpty()
                            ? List.of()
                            : new ArrayList<>(new LinkedHashSet<>(skillNames));
            List<SkillSourceSpec> skillSources =
                    skills != null && !skills.getSources().isEmpty()
                            ? new ArrayList<>(skills.getSources())
                            : List.of();
            if (!normalizedSkillNames.isEmpty() || !skillSources.isEmpty()) {
                Map<String, Object> binding = new LinkedHashMap<>();
                binding.put(SKILLS_ARGUMENT, normalizedSkillNames);
                binding.put(SKILLS_SOURCES_ARGUMENT, skillSources);
                Map<String, Object> bindings = new LinkedHashMap<>();
                bindings.put(DEFAULT_MODEL_ROUTER, binding);
                actionConfig.put(ROUTER_SKILL_BINDINGS_CONFIG_KEY, bindings);
            }
        }

        if (builder.budget != null) actionConfig.put("budget", builder.budget);
        if (outputSchema != null) {
            String jsonSchema;
            if (outputSchema instanceof RowTypeInfo) {
                RowTypeInfo rowType = (RowTypeInfo) outputSchema;
                String rowSchema = renderRowTypeJsonSchema(rowType);
                jsonSchema = rowSchema != null ? rowSchema : rowType.toString();
                outputSchema = new OutputSchema(rowType);
            } else if (outputSchema instanceof Class) {
                Class<?> schemaClass = (Class<?>) outputSchema;
                try {
                    jsonSchema = mapper.generateJsonSchema(schemaClass).getSchemaNode().toString();
                } catch (JsonMappingException | IllegalArgumentException e) {
                    // Both are reachable: a class whose getters disagree on a property name fails
                    // the mapping, and one that would not serialize as a JSON object at all is
                    // refused by the generator with an IllegalArgumentException naming no remedy.
                    throw new IllegalArgumentException(
                            String.format(
                                    "Output schema %s cannot be rendered as a JSON Schema, so it"
                                            + " cannot constrain the response. Use a schema whose"
                                            + " fields are all JSON-Schema-renderable, or pass no"
                                            + " output schema. Rendering it reported: %s",
                                    schemaClass.getName(), e.getMessage()),
                            e);
                } catch (StackOverflowError e) {
                    // The generator carries no cycle guard, so a class that reaches itself
                    // through its own members recurses until the stack is gone. A separate clause
                    // rather than another type on the union above because the error carries no
                    // message to quote, so this case has to name the cause itself.
                    throw new IllegalArgumentException(
                            String.format(
                                    "Output schema %s is self-referential, so rendering it as a"
                                            + " JSON Schema does not terminate and it cannot"
                                            + " constrain the response. Use a schema that does not"
                                            + " refer back to itself, or pass no output schema.",
                                    schemaClass.getName()),
                            e);
                }
            } else {
                throw new IllegalArgumentException(
                        String.format(
                                "Output schema %s is not supported. It must be a RowTypeInfo or"
                                        + " a Pojo class.",
                                outputSchema.getClass().getName()));
            }
            Prompt schemaPrompt =
                    Prompt.fromText(
                            String.format(
                                    "The final response should be json format, and match the schema %s",
                                    jsonSchema));
            this.addResource(DEFAULT_SCHEMA_PROMPT, ResourceType.PROMPT, schemaPrompt);
            if (modelRouter == null) {
                this.addResource(
                        DEFAULT_NATIVE_SCHEMA_PROMPT,
                        ResourceType.PROMPT,
                        Prompt.fromText(NATIVE_SCHEMA_PROMPT_PREFIX + jsonSchema));
            }
            actionConfig.put("output_schema", outputSchema);
        }

        if (prompt != null) {
            this.addResource(DEFAULT_USER_PROMPT, ResourceType.PROMPT, prompt);
            actionConfig.put(HAS_USER_PROMPT, true);
        }

        try {
            Method method =
                    this.getClass().getMethod("startAction", Event.class, RunnerContext.class);
            this.addAction(new String[] {InputEvent.EVENT_TYPE}, method, actionConfig);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "Can't find the method startAction, this must be a bug.");
        }

        if (builder.skills != null && !builder.skills.getSources().isEmpty()) {
            this.addResource(SKILLS_RESOURCE_NAME, ResourceType.SKILLS, builder.skills);
        }
    }

    private static boolean isJavaRouterDescriptor(ResourceDescriptor descriptor) {
        return !"python".equals(descriptor.getLanguage())
                && descriptor.getClazz() != null
                && JAVA_ROUTER_TARGETS.contains(descriptor.getClazz());
    }

    private static boolean isPythonRouterDescriptor(ResourceDescriptor descriptor) {
        if (!"python".equals(descriptor.getLanguage())) {
            return false;
        }
        String module = descriptor.getModule() == null ? "" : descriptor.getModule();
        String clazz = descriptor.getClazz() == null ? "" : descriptor.getClazz();
        return PYTHON_ROUTER_TARGETS.contains(module + ":" + clazz);
    }

    private static boolean isRouterDescriptor(ResourceDescriptor descriptor) {
        return isJavaRouterDescriptor(descriptor) || isPythonRouterDescriptor(descriptor);
    }

    private static void validateModelRouterDescriptor(ResourceDescriptor descriptor) {
        if ("python".equals(descriptor.getLanguage())) {
            throw new IllegalArgumentException(
                    "Model router in a Java ReActAgent must be a Java descriptor (got language"
                            + " 'python').");
        }
        if (!isJavaRouterDescriptor(descriptor)) {
            throw new IllegalArgumentException(
                    String.format(
                            "modelRouter must be built with ModelRouter.of(...).build(), got target"
                                    + " '%s'.",
                            descriptor.getClazz()));
        }
        Map<String, Object> args = descriptor.getInitialArguments();
        if (args == null) {
            throw new IllegalArgumentException(
                    String.format(
                            "ModelRouter declares no arguments; it needs at least '%s'.",
                            ModelRouter.CANDIDATES_KEY));
        }
        Object typeTagValue = args.get(ModelRouter.STRATEGY_TYPE_KEY);
        if (typeTagValue != null && !(typeTagValue instanceof String)) {
            throw new IllegalArgumentException(
                    String.format(
                            "ModelRouter declares '%s' as %s; expected a strategy type tag string.",
                            ModelRouter.STRATEGY_TYPE_KEY,
                            typeTagValue.getClass().getSimpleName()));
        }
        String typeTag = (String) typeTagValue;

        Object strategyArgsValue = args.get(ModelRouter.STRATEGY_ARGS_KEY);
        if (strategyArgsValue != null && !(strategyArgsValue instanceof Map)) {
            throw new IllegalArgumentException(
                    String.format(
                            "ModelRouter declares '%s' as %s; expected a map.",
                            ModelRouter.STRATEGY_ARGS_KEY,
                            strategyArgsValue.getClass().getSimpleName()));
        }
        Object executorClassValue = args.get(ModelRouter.STRATEGY_EXECUTOR_CLASS_KEY);
        if (executorClassValue != null && !(executorClassValue instanceof String)) {
            throw new IllegalArgumentException(
                    String.format(
                            "ModelRouter declares '%s' as %s; expected a class name string.",
                            ModelRouter.STRATEGY_EXECUTOR_CLASS_KEY,
                            executorClassValue.getClass().getSimpleName()));
        }

        Escalation escalation = Escalation.fromArguments("ModelRouter", args).orElse(null);
        if (escalation != null) {
            escalation.validate("ModelRouter");
        }
        if (typeTag == null && escalation == null) {
            throw new IllegalArgumentException(
                    String.format(
                            "ModelRouter declares no routing strategy ('%s' missing from its"
                                    + " descriptor) and no escalation tiers.",
                            ModelRouter.STRATEGY_TYPE_KEY));
        }

        RoutingStrategy strategy;
        if (typeTag == null) {
            strategy = Strategies.rules(Collections.emptyMap());
        } else {
            @SuppressWarnings("unchecked")
            Map<String, Object> strategyArgs =
                    strategyArgsValue == null
                            ? Collections.emptyMap()
                            : (Map<String, Object>) strategyArgsValue;
            strategy =
                    RoutingStrategy.parse(
                            RoutingStrategyType.fromTag(typeTag),
                            strategyArgs,
                            (String) executorClassValue);
            strategy.validate();
        }

        Object rawCandidates = args.get(ModelRouter.CANDIDATES_KEY);
        if (!(rawCandidates instanceof List)) {
            String shape =
                    rawCandidates == null ? "missing" : rawCandidates.getClass().getSimpleName();
            throw new IllegalArgumentException(
                    String.format(
                            "ModelRouter declares '%s' as %s; expected a list of candidate names.",
                            ModelRouter.CANDIDATES_KEY, shape));
        }
        List<?> candidates = (List<?>) rawCandidates;
        RoutingCandidateValidator.validate(
                "ModelRouter", candidates, args.get(ModelRouter.DEFAULT_MODEL_KEY));

        @SuppressWarnings("unchecked")
        List<String> candidateNames = (List<String>) candidates;
        for (String candidateName : candidateNames) {
            if (RESERVED_MODEL_NAMES.contains(candidateName)) {
                throw new IllegalArgumentException(
                        String.format(
                                "Model router candidate name '%s' is reserved for internal"
                                        + " ReActAgent resources.",
                                candidateName));
            }
        }

        if (escalation != null) {
            escalation.requireTiersAreCandidates("ModelRouter", candidateNames);
        }

        Object candidateDescriptions = args.get(ModelRouter.CANDIDATE_DESCRIPTIONS_KEY);
        if (candidateDescriptions != null && !(candidateDescriptions instanceof Map)) {
            throw new IllegalArgumentException(
                    String.format(
                            "ModelRouter declares '%s' as %s; expected a map of candidate name to"
                                    + " description.",
                            ModelRouter.CANDIDATE_DESCRIPTIONS_KEY,
                            candidateDescriptions.getClass().getSimpleName()));
        }
        if (candidateDescriptions != null) {
            RoutingCandidateValidator.requireStringDescriptions(
                    "ModelRouter", candidateNames, (Map<?, ?>) candidateDescriptions);
        }

        if (strategy.getType() == RoutingStrategyType.RULE_BASED) {
            Object rawRules = strategy.getArguments().get(RoutingStrategy.ARG_RULES);
            if (rawRules instanceof Map) {
                Set<String> allowed = new LinkedHashSet<>(candidateNames);
                for (Object ruleTarget : ((Map<?, ?>) rawRules).keySet()) {
                    if (!allowed.contains(ruleTarget)) {
                        throw new IllegalArgumentException(
                                String.format(
                                        "ModelRouter has a rule targeting '%s', which is not a"
                                                + " declared candidate (%s).",
                                        ruleTarget, candidateNames));
                    }
                }
            }
        } else if (strategy.getType() == RoutingStrategyType.DECISION_MODEL) {
            RoutingCandidateValidator.requireDescriptionsForDecisionStrategy(
                    "ModelRouter",
                    strategy,
                    candidateNames,
                    candidateDescriptions == null ? null : (Map<?, ?>) candidateDescriptions);
        }
    }

    /**
     * Returns the JSON Schema of {@code rowType}: every field required, with no additional
     * properties.
     *
     * @return the schema as compact JSON, or {@code null} when a field has no supported mapping in
     *     this renderer, such as a char, date or instant field, which the caller then describes
     *     another way.
     */
    @Nullable
    private static String renderRowTypeJsonSchema(RowTypeInfo rowType) {
        ObjectNode schema = ROW_SCHEMA_MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = ROW_SCHEMA_MAPPER.createArrayNode();
        String[] names = rowType.getFieldNames();
        for (int i = 0; i < names.length; i++) {
            String jsonType = jsonType(rowType.getTypeAt(i));
            if (jsonType == null) {
                return null;
            }
            properties.putObject(names[i]).put("type", jsonType);
            required.add(names[i]);
        }
        schema.set("required", required);
        schema.put("additionalProperties", false);
        try {
            return ROW_SCHEMA_MAPPER.writeValueAsString(schema);
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    @Nullable
    private static String jsonType(TypeInformation<?> type) {
        if (BasicTypeInfo.STRING_TYPE_INFO.equals(type)) {
            return "string";
        } else if (BasicTypeInfo.BOOLEAN_TYPE_INFO.equals(type)) {
            return "boolean";
        } else if (BasicTypeInfo.BYTE_TYPE_INFO.equals(type)
                || BasicTypeInfo.SHORT_TYPE_INFO.equals(type)
                || BasicTypeInfo.INT_TYPE_INFO.equals(type)
                || BasicTypeInfo.LONG_TYPE_INFO.equals(type)
                || BasicTypeInfo.BIG_INT_TYPE_INFO.equals(type)) {
            return "integer";
        } else if (BasicTypeInfo.FLOAT_TYPE_INFO.equals(type)
                || BasicTypeInfo.DOUBLE_TYPE_INFO.equals(type)
                || BasicTypeInfo.BIG_DEC_TYPE_INFO.equals(type)) {
            return "number";
        }
        return null;
    }

    private static ResourceDescriptor withSkillsSources(
            ResourceDescriptor descriptor, Skills skills) {
        if (skills == null || skills.getSources().isEmpty()) {
            return descriptor;
        }
        Map<String, Object> arguments =
                descriptor.getInitialArguments() == null
                        ? new HashMap<>()
                        : new HashMap<>(descriptor.getInitialArguments());
        arguments.put(SKILLS_SOURCES_ARGUMENT, skills.getSources());
        // Rebuilt through the language dispatch so a Python chat model stays a Python declaration.
        return ResourceDescriptor.fromJson(
                descriptor.getLanguage(), descriptor.getModule(), descriptor.getClazz(), arguments);
    }

    private static ResourceDescriptor withSkills(
            ResourceDescriptor descriptor, @Nullable List<String> skills) {
        if (skills == null || skills.isEmpty()) {
            return descriptor;
        }
        Map<String, Object> arguments =
                descriptor.getInitialArguments() == null
                        ? new HashMap<>()
                        : new HashMap<>(descriptor.getInitialArguments());
        @SuppressWarnings("unchecked")
        List<String> declared = (List<String>) arguments.get(SKILLS_ARGUMENT);
        Set<String> merged = new LinkedHashSet<>(declared == null ? List.of() : declared);
        merged.addAll(skills);
        arguments.put(SKILLS_ARGUMENT, new ArrayList<>(merged));
        // Rebuilt through the language dispatch so a Python chat model stays a Python declaration.
        return ResourceDescriptor.fromJson(
                descriptor.getLanguage(), descriptor.getModule(), descriptor.getClazz(), arguments);
    }

    /**
     * Whether {@code input} is a map holding a single "input" entry - the one structured shape
     * {@link #startAction} converts without a user-supplied prompt, so a sub-agent declared with a
     * single "input" field needs no prompt. Keyed by equals, so a non-String key never matches.
     */
    private static boolean isSingleInputMap(Object input) {
        return input instanceof Map
                && ((Map<?, ?>) input).size() == 1
                && ((Map<?, ?>) input).containsKey("input");
    }

    @Internal
    public static void startAction(Event event, RunnerContext ctx) {
        // Built-in events reach an action as their concrete subclass (restored at the JSON
        // boundary), so the dispatched InputEvent is cast directly.
        InputEvent inputEvent = (InputEvent) event;
        Object input = inputEvent.getInput();

        Prompt userPrompt =
                Boolean.TRUE.equals(ctx.getActionConfigValue(HAS_USER_PROMPT))
                        ? declaredPrompt(ctx, DEFAULT_USER_PROMPT)
                        : null;

        List<ChatMessage> inputMessages = new ArrayList<>();
        // A String is not a primitive wrapper, but the documented input contract covers it like
        // one: without a prompt it becomes the user message, with a prompt it fills the {input}
        // placeholder.
        if (input instanceof String || ClassUtils.isPrimitiveOrWrapper(input.getClass())) {
            if (userPrompt != null) {
                inputMessages =
                        userPrompt.formatMessages(
                                MessageRole.USER, Map.of("input", String.valueOf(input)));
            } else {
                inputMessages.add(new ChatMessage(MessageRole.USER, String.valueOf(input)));
            }
        } else {
            if (userPrompt == null) {
                if (isSingleInputMap(input)) {
                    // The one structured shape that works without a user-supplied prompt: a
                    // single "input" entry, the arguments of a model-driven call against an
                    // input schema declaring only that field. The value becomes the user message
                    // directly, mirroring the prompt-less primitive branch.
                    inputMessages.add(
                            new ChatMessage(
                                    MessageRole.USER,
                                    String.valueOf(((Map<?, ?>) input).get("input"))));
                } else {
                    throw new RuntimeException(
                            String.format(
                                    "The input type is %s, which is not primitive types,"
                                            + " user should provide prompt to help convert it to"
                                            + " ChatMessage",
                                    input.getClass()));
                }
            } else {
                Map<String, String> fields = new HashMap<>();
                if (input instanceof Row) {
                    Row userInput = (Row) input;
                    for (String name : Objects.requireNonNull(userInput.getFieldNames(true))) {
                        fields.put(name, String.valueOf(userInput.getField(name)));
                    }
                } else if (input instanceof Map) {
                    for (Map.Entry<?, ?> entry : ((Map<?, ?>) input).entrySet()) {
                        fields.put(
                                String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                    }
                } else { // regard as pojo
                    ObjectMapper objectMapper = new ObjectMapper();
                    try {
                        // A read into the raw Map.class ignores the declared String values, so JSON
                        // numbers and booleans come back as Integer/Boolean. Stringify every value
                        // like the Map branch above, otherwise Prompt#format fails with a bare
                        // ClassCastException when it casts a placeholder value to String.
                        Map<?, ?> pojoFields =
                                mapper.readValue(objectMapper.writeValueAsString(input), Map.class);
                        for (Map.Entry<?, ?> entry : pojoFields.entrySet()) {
                            fields.put(
                                    String.valueOf(entry.getKey()),
                                    String.valueOf(entry.getValue()));
                        }
                    } catch (JsonProcessingException e) {
                        throw new RuntimeException(
                                String.format(
                                        "Input must be primitive type, Row, Map or Pojo, but is %s",
                                        input.getClass()));
                    }
                }

                inputMessages = userPrompt.formatMessages(MessageRole.USER, fields);
            }
        }

        Object outputSchema = ctx.getActionConfigValue("output_schema");

        if (outputSchema != null) {
            Prompt schemaPrompt = declaredPrompt(ctx, DEFAULT_SCHEMA_PROMPT);
            // A plan built before the native prompt existed has none, and then adds no
            // instruction on the native path.
            Prompt instruction =
                    appliesSchemaNatively(ctx, outputSchema)
                            ? promptOrNull(ctx, DEFAULT_NATIVE_SCHEMA_PROMPT)
                            : schemaPrompt;
            if (instruction != null) {
                List<ChatMessage> instruct =
                        instruction.formatMessages(MessageRole.SYSTEM, Map.of());
                int index = ChatMessage.findFirstSystemMessage(inputMessages);
                inputMessages.addAll(index + 1, instruct);
            }
        }

        ReActLoopBudget budget = (ReActLoopBudget) ctx.getActionConfigValue("budget");
        boolean useModelRouter = Boolean.TRUE.equals(ctx.getActionConfigValue(USE_MODEL_ROUTER));
        String targetModel = useModelRouter ? DEFAULT_MODEL_ROUTER : DEFAULT_CHAT_MODEL;
        ctx.sendEvent(
                new ChatRequestEvent(targetModel, inputMessages)
                        .withOutputSchema(outputSchema)
                        .withBudget(budget));
    }

    @Nullable
    private static Prompt promptOrNull(RunnerContext ctx, String name) {
        try {
            return (Prompt) ctx.getResource(name, ResourceType.PROMPT);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Whether the default chat model enforces the schema through the provider. If so, the loop is
     * told the schema's fields without being asked for JSON, and the schema is applied on the final
     * conversion. When routing through a {@code ModelRouter}, returns {@code false} so the JSON
     * instruction is kept during reasoning while each selected candidate still applies native
     * finalization where supported. Any failure to answer, other than cancellation, keeps the JSON
     * instruction: an infeasible NATIVE strategy is reported by the chat model call itself.
     */
    private static boolean appliesSchemaNatively(RunnerContext ctx, Object outputSchema) {
        if (Boolean.TRUE.equals(ctx.getActionConfigValue(USE_MODEL_ROUTER))) {
            return false;
        }
        try {
            Resource chatModel = ctx.getResource(DEFAULT_CHAT_MODEL, ResourceType.CHAT_MODEL);
            return chatModel instanceof BaseChatModelSetup
                    && ((BaseChatModelSetup) chatModel)
                            .willApplyNativeStructuredOutput(outputSchema);
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.debug(
                    "Keeping the JSON schema instruction: native structured output is unresolved.",
                    e);
            return false;
        }
    }

    /**
     * Resolves a built-in prompt the running scope's action config declares. The constructor
     * registers the prompt together with its declaration, so a failed lookup is a broken plan and
     * is reported rather than silently dropping the prompt.
     */
    private static Prompt declaredPrompt(RunnerContext ctx, String name) {
        try {
            return (Prompt) ctx.getResource(name, ResourceType.PROMPT);
        } catch (Exception e) {
            throw new IllegalStateException(
                    String.format(
                            "Prompt %s is declared by this agent's action config but cannot be"
                                    + " resolved.",
                            name),
                    e);
        }
    }

    @Action(EventType.ChatResponseEvent)
    @Internal
    public static void stopAction(Event event, RunnerContext ctx) {
        ChatResponseEvent chatResponse = (ChatResponseEvent) event;
        ChatResult response = chatResponse.getResponse();

        Object output;
        if (chatResponse.getStructuredOutput() != null) {
            output = chatResponse.getStructuredOutput();
        } else {
            output = response.getText();
        }

        ctx.sendEvent(new OutputEvent(output));
    }

    /** Named configuration for a ReAct agent and the budget of each loop it starts. */
    public static final class Builder {
        @Nullable private final ResourceDescriptor chatModel;
        @Nullable private final ResourceDescriptor modelRouter;
        @Nullable private Prompt prompt;
        @Nullable private Object outputSchema;
        @Nullable private List<String> skillNames;
        @Nullable private Skills skills;
        @Nullable private ReActLoopBudget budget;

        private Builder(
                @Nullable ResourceDescriptor chatModel, @Nullable ResourceDescriptor modelRouter) {
            this.chatModel = chatModel;
            this.modelRouter = modelRouter;
        }

        /**
         * Sets the prompt used to format inputs as user messages; null uses the default input
         * handling.
         */
        public Builder prompt(@Nullable Prompt prompt) {
            this.prompt = prompt;
            return this;
        }

        /**
         * Sets a POJO class or a flat {@link RowTypeInfo} with basic field types for structured
         * output; null leaves the output unconstrained.
         */
        public Builder outputSchema(@Nullable Object outputSchema) {
            this.outputSchema = outputSchema;
            return this;
        }

        /**
         * Adds skill names after those declared by the model descriptor(s), keeping the first
         * occurrence of each name. Null or empty adds nothing. Referenced skills must be registered
         * on the agent or its environment.
         */
        public Builder skillNames(@Nullable List<String> skillNames) {
            this.skillNames = skillNames == null ? null : new ArrayList<>(skillNames);
            return this;
        }

        /**
         * Registers the supplied skill sources on the agent and exposes all their skills to the
         * model (or router candidates), alongside any explicit skill names. Null or empty adds
         * nothing.
         */
        public Builder skills(@Nullable Skills skills) {
            this.skills = skills;
            return this;
        }

        /** Sets the budget for each chat loop; null uses the job-level defaults. */
        @Experimental(since = ApiVersions.V1_0_0)
        public Builder budget(@Nullable ReActLoopBudget budget) {
            this.budget = budget;
            return this;
        }

        /** Creates an agent from the current configuration. */
        public ReActAgent build() {
            return new ReActAgent(this);
        }
    }
}
