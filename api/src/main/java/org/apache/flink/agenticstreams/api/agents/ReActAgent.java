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

package org.apache.flink.agenticstreams.api.agents;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.ClassUtils;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.types.Row;

import javax.annotation.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Built-in ReAct Agent implementation based on the function call ability of llm.
 *
 * <p>The chat action applies the output schema using the selected model's strategy.
 */
@Stable(since = ApiVersions.V1_0_0)
public class ReActAgent extends Agent {
    private static final String DEFAULT_CHAT_MODEL = "_default_chat_model";
    private static final String DEFAULT_USER_PROMPT = "_default_user_prompt";

    private static final String SKILLS_ARGUMENT = "skills";
    private static final String SKILLS_SOURCES_ARGUMENT = "skills_sources";
    private static final String SKILLS_RESOURCE_NAME = "_react_agent_skills";

    // Look up the user prompt only when declared locally. A sub-agent's resource lookup
    // can otherwise resolve its parent's prompt under the same name.
    private static final String HAS_USER_PROMPT = "has_user_prompt";

    private static final ObjectMapper mapper = new ObjectMapper();

    /** Creates a builder with a non-null chat model descriptor, which is never modified. */
    public static Builder builder(ResourceDescriptor chatModel) {
        return new Builder(chatModel);
    }

    private ReActAgent(Builder builder) {
        ResourceDescriptor descriptor = withSkills(builder.chatModel, builder.skillNames);
        this.addResource(
                DEFAULT_CHAT_MODEL,
                ResourceType.CHAT_MODEL,
                withSkillsSources(descriptor, builder.skills));
        Prompt prompt = builder.prompt;
        Object outputSchema = builder.outputSchema;
        Map<String, Object> actionConfig = new HashMap<>();

        if (builder.budget != null) actionConfig.put("budget", builder.budget);
        if (outputSchema != null) {
            if (outputSchema instanceof RowTypeInfo) {
                outputSchema = new OutputSchema((RowTypeInfo) outputSchema);
            } else if (outputSchema instanceof Class) {
                // Keep reporting unrenderable classes at agent construction.
                OutputSchemaRenderer.render(outputSchema);
            } else {
                throw new IllegalArgumentException(
                        String.format(
                                "Output schema %s is not supported. It must be a RowTypeInfo or"
                                        + " a Pojo class.",
                                outputSchema.getClass().getName()));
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

    private static ResourceDescriptor withSkillsSources(
            ResourceDescriptor descriptor, Skills skills) {
        if (skills == null || skills.getSources().isEmpty()) {
            return descriptor;
        }
        Map<String, Object> arguments = new HashMap<>(descriptor.getInitialArguments());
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
        Map<String, Object> arguments = new HashMap<>(descriptor.getInitialArguments());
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

        ReActLoopBudget budget = (ReActLoopBudget) ctx.getActionConfigValue("budget");
        ctx.sendEvent(
                new ChatRequestEvent(DEFAULT_CHAT_MODEL, inputMessages)
                        .withOutputSchema(outputSchema)
                        .withBudget(budget));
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
        private final ResourceDescriptor chatModel;
        @Nullable private Prompt prompt;
        @Nullable private Object outputSchema;
        @Nullable private List<String> skillNames;
        @Nullable private Skills skills;
        @Nullable private ReActLoopBudget budget;

        private Builder(ResourceDescriptor chatModel) {
            this.chatModel = Objects.requireNonNull(chatModel, "chatModel");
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
         * Adds skill names after those declared by the model descriptor, keeping the first
         * occurrence of each name. Null or empty adds nothing. Referenced skills must be registered
         * on the agent or its environment.
         */
        public Builder skillNames(@Nullable List<String> skillNames) {
            this.skillNames = skillNames == null ? null : new ArrayList<>(skillNames);
            return this;
        }

        /**
         * Registers the supplied skill sources on the agent and exposes all their skills to the
         * model, alongside any explicit skill names. Null or empty adds nothing. Use {@link
         * Skills#combine} to pass sources of different kinds. For skills available only from
         * separately registered sources, list their names in {@link #skillNames(List)} or in the
         * chat model descriptor.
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
