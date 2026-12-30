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

package org.apache.flink.agenticstreams.api.event;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.agents.ReActLoopBudget;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Event representing a request for chat. */
@Stable(since = ApiVersions.V1_0_0)
public class ChatRequestEvent extends Event {

    public static final String EVENT_TYPE = EventType.ChatRequestEvent;

    private static final String CONTEXT_MANAGEMENT = "context_management";

    /**
     * Restores the nested attributes: the messages, the budget and the context management policy.
     * Integer fields are read strictly: a string or a fraction is not taken for the integer it
     * could be converted to, and an empty string is not taken for a field that is not set. So a
     * {@code budget} with {@code "max_turns": "5"} or {@code "max_tokens": 1000.5} is rejected,
     * where Jackson's default coercion read {@code 5} and {@code 1000}.
     */
    private static final ObjectMapper MAPPER =
            JacksonMapperFactory.builder()
                    .withCoercionConfig(
                            LogicalType.Integer,
                            config ->
                                    config.setCoercion(
                                                    CoercionInputShape.String, CoercionAction.Fail)
                                            .setCoercion(
                                                    CoercionInputShape.EmptyString,
                                                    CoercionAction.Fail)
                                            .setCoercion(
                                                    CoercionInputShape.Float, CoercionAction.Fail))
                    .build();

    /**
     * The fixed cross-language attribute schema for this event: {@code model} and {@code messages}
     * are required, {@code prompt_args}, {@code output_schema}, {@code user_context}, {@code
     * budget}, and {@code context_management} are optional, and no other attribute is allowed.
     * {@link #fromEvent} enforces it at the JSON boundary. {@code user_context} is
     * application-defined data propagated to the response; it is not part of the prompt. {@code
     * context_management} is the {@link ContextManagementPolicy} of this request, or its serialized
     * map.
     */
    private static final List<BuiltInAttribute> ATTRIBUTE_SCHEMA =
            List.of(
                    BuiltInAttribute.required("model", String.class),
                    BuiltInAttribute.requiredList(
                            "messages",
                            "a ChatMessage or its serialized map",
                            ChatMessage.class,
                            Map.class),
                    BuiltInAttribute.optional("prompt_args", Map.class),
                    BuiltInAttribute.optionalUntyped("output_schema"),
                    BuiltInAttribute.optional(UserDefinedContext.ATTRIBUTE, Map.class),
                    BuiltInAttribute.optionalUntyped("budget"),
                    BuiltInAttribute.optionalUntyped(CONTEXT_MANAGEMENT));

    /** Creates a chat request with no optional settings. */
    public ChatRequestEvent(String model, List<ChatMessage> messages) {
        super(EVENT_TYPE);
        setAttr("model", model);
        setAttr("messages", new ArrayList<>(messages));
        setAttr("prompt_args", Collections.emptyMap());
    }

    @JsonCreator
    public ChatRequestEvent(
            @JsonProperty("id") UUID id,
            @JsonProperty("attributes") Map<String, Object> attributes) {
        super(id, EVENT_TYPE, normalizeAttributes(attributes));
    }

    /**
     * Reconstructs a typed ChatRequestEvent from a base Event, deserializing nested types.
     *
     * <p>Enforces the fixed cross-language attribute schema: {@code model} and {@code messages} are
     * required, {@code prompt_args}, {@code output_schema}, {@code user_context}, {@code budget},
     * and {@code context_management} are optional, no other attribute is allowed, {@code model}
     * must be a string, and every {@code messages} element must be a {@link ChatMessage} or its
     * serialized map — an element such as a bare number is rejected rather than silently dropped.
     *
     * @param event the base event containing chat request data in attributes
     * @return a typed ChatRequestEvent
     * @throws IllegalArgumentException if the event violates the attribute schema
     */
    public static ChatRequestEvent fromEvent(Event event) {
        validateAttributeSchema(EVENT_TYPE, event.getAttributes(), ATTRIBUTE_SCHEMA);
        return reconstructFrom(event, ChatRequestEvent::new);
    }

    /** Sets prompt arguments. {@code null} resets them to an empty map. Returns this event. */
    public ChatRequestEvent withPromptArgs(@Nullable Map<String, Object> promptArgs) {
        // Kryo restores maps by adding entries; older versions cannot restore Map.of().
        setAttr(
                "prompt_args",
                promptArgs != null ? new LinkedHashMap<>(promptArgs) : Collections.emptyMap());
        return this;
    }

    /** Sets the structured-output schema. {@code null} omits it. Returns this event. */
    @Experimental(since = ApiVersions.V1_0_0)
    public ChatRequestEvent withOutputSchema(@Nullable Object outputSchema) {
        if (outputSchema == null) {
            getAttributes().remove("output_schema");
        } else {
            setAttr("output_schema", outputSchema);
        }
        return this;
    }

    /**
     * Sets application-defined data propagated to the response. {@code null} omits it. Returns this
     * event.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public ChatRequestEvent withUserContext(@Nullable Map<String, Object> userContext) {
        UserDefinedContext.set(this, userContext);
        return this;
    }

    /** Sets the request budget. {@code null} omits it. Returns this event. */
    @Experimental(since = ApiVersions.V1_0_0)
    public ChatRequestEvent withBudget(@Nullable ReActLoopBudget budget) {
        if (budget == null) {
            getAttributes().remove("budget");
        } else {
            setAttr("budget", budget);
        }
        return this;
    }

    /**
     * Sets the policy of this request, which replaces the agent's default policy as a whole. With
     * {@code null}, the request uses the agent's default policy.
     *
     * @return this event
     */
    @Experimental(inProgress = true)
    public ChatRequestEvent withContextManagement(@Nullable ContextManagementPolicy policy) {
        if (policy == null) {
            getAttributes().remove(CONTEXT_MANAGEMENT);
        } else {
            setAttr(CONTEXT_MANAGEMENT, policy);
        }
        return this;
    }

    @JsonIgnore
    public String getModel() {
        return (String) getAttr("model");
    }

    @JsonIgnore
    @SuppressWarnings("unchecked")
    public List<ChatMessage> getMessages() {
        return (List<ChatMessage>) getAttr("messages");
    }

    @JsonIgnore
    @SuppressWarnings("unchecked")
    public Map<String, Object> getPromptArgs() {
        Map<String, Object> args = (Map<String, Object>) getAttr("prompt_args");
        return args != null ? args : Collections.emptyMap();
    }

    @JsonIgnore
    @Nullable
    @Experimental(since = ApiVersions.V1_0_0)
    public Object getOutputSchema() {
        return getAttr("output_schema");
    }

    /**
     * Returns application-defined data to propagate to the matching {@link ChatResponseEvent}, or
     * {@code null} when this request omitted it. The map is not added to messages or prompt
     * arguments.
     */
    @JsonIgnore
    @Nullable
    @Experimental(since = ApiVersions.V1_0_0)
    public Map<String, Object> getUserContext() {
        return UserDefinedContext.get(this);
    }

    @JsonIgnore
    @Nullable
    @Experimental(since = ApiVersions.V1_0_0)
    public ReActLoopBudget getBudget() {
        return (ReActLoopBudget) getAttr("budget");
    }

    /**
     * Returns the policy set on this request, or {@code null} when the request uses the agent's
     * default policy.
     */
    @JsonIgnore
    @Nullable
    @Experimental(inProgress = true)
    public ContextManagementPolicy getContextManagement() {
        return (ContextManagementPolicy) getAttr(CONTEXT_MANAGEMENT);
    }

    /** Converts nested attributes back to their typed forms. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeAttributes(Map<String, Object> attributes) {
        List<?> rawMessages = (List<?>) attributes.get("messages");
        if (rawMessages != null) {
            List<ChatMessage> messages = new ArrayList<>();
            for (Object m : rawMessages) {
                if (m instanceof ChatMessage) {
                    messages.add((ChatMessage) m);
                } else if (m instanceof Map) {
                    messages.add(MAPPER.convertValue(m, ChatMessage.class));
                }
            }
            attributes.put("messages", messages);
        }
        Object budget = attributes.get("budget");
        if (budget instanceof Map) {
            attributes.put("budget", MAPPER.convertValue(budget, ReActLoopBudget.class));
        }
        Object policy = attributes.get(CONTEXT_MANAGEMENT);
        if (policy instanceof Map) {
            attributes.put(
                    CONTEXT_MANAGEMENT, MAPPER.convertValue(policy, ContextManagementPolicy.class));
        }
        return attributes;
    }
}
