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

package org.apache.flink.agents.api.event;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Event representing a tool call request */
@Stable(since = ApiVersions.V1_0_0)
public class ToolRequestEvent extends Event {

    public static final String EVENT_TYPE = "_tool_request_event";

    private static final List<BuiltInAttribute> ATTRIBUTE_SCHEMA =
            List.of(
                    BuiltInAttribute.optional("model", String.class),
                    BuiltInAttribute.requiredList(
                            "tool_calls", "a tool call", Map.class, ToolCallBlock.class),
                    BuiltInAttribute.optional(UserDefinedContext.ATTRIBUTE, Map.class),
                    BuiltInAttribute.optionalUuid(ChatRequestId.ATTRIBUTE));

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Invokes registered tools directly without a chat model. */
    @Experimental(since = ApiVersions.V1_0_0)
    public ToolRequestEvent(List<ToolCallBlock> toolCalls) {
        super(EVENT_TYPE);
        setAttr("tool_calls", validate(toolCalls));
    }

    public ToolRequestEvent(@Nullable String model, List<ToolCallBlock> toolCalls) {
        this(toolCalls);
        if (model != null) {
            setAttr("model", model);
        }
    }

    @JsonCreator
    public ToolRequestEvent(
            @JsonProperty("id") UUID id,
            @JsonProperty("attributes") Map<String, Object> attributes) {
        super(id, EVENT_TYPE, attributes);
        setAttr("tool_calls", validate(restoreToolCalls((List<?>) getAttr("tool_calls"))));
        ChatRequestId.restore(this);
    }

    /**
     * Reconstructs a typed ToolRequestEvent from a base Event.
     *
     * @param event the base event containing tool request data in attributes
     * @return a typed ToolRequestEvent
     */
    public static ToolRequestEvent fromEvent(Event event) {
        validateAttributeSchema(EVENT_TYPE, event.getAttributes(), ATTRIBUTE_SCHEMA);
        return reconstructFrom(event, ToolRequestEvent::new);
    }

    /**
     * Sets application-defined data propagated to the response. {@code null} omits it. Returns this
     * event.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public ToolRequestEvent withUserContext(@Nullable Map<String, Object> userContext) {
        UserDefinedContext.set(this, userContext);
        return this;
    }

    /** Marks this request as issued by the tool loop of a chat request. Set by the framework. */
    @Internal
    public ToolRequestEvent withChatRequestId(@Nullable UUID chatRequestId) {
        ChatRequestId.set(this, chatRequestId);
        return this;
    }

    /** Returns the model restricting the allowed tools, or null for a direct invocation. */
    @JsonIgnore
    @Nullable
    public String getModel() {
        return (String) getAttr("model");
    }

    @JsonIgnore
    @SuppressWarnings("unchecked")
    public List<ToolCallBlock> getToolCalls() {
        return Collections.unmodifiableList((List<ToolCallBlock>) getAttr("tool_calls"));
    }

    /**
     * Returns application-defined data to propagate to the matching {@link ToolResponseEvent}, or
     * {@code null} when this request omitted it. The map is not added to tool-call arguments.
     */
    @JsonIgnore
    @Nullable
    @Experimental(since = ApiVersions.V1_0_0)
    public Map<String, Object> getUserContext() {
        return UserDefinedContext.get(this);
    }

    /**
     * Returns the ID of the {@link ChatRequestEvent} whose tool loop issued this request, or {@code
     * null} when an application sent it directly.
     */
    @JsonIgnore
    @Nullable
    @Experimental(since = ApiVersions.V1_0_0)
    public UUID getChatRequestId() {
        return ChatRequestId.get(this);
    }

    @Override
    public String toString() {
        return "ToolRequestEvent{"
                + "model='"
                + getModel()
                + '\''
                + ", toolCalls="
                + getToolCalls()
                + '}';
    }

    private static List<ToolCallBlock> restoreToolCalls(List<?> values) {
        List<ToolCallBlock> calls = new ArrayList<>();
        for (Object value : values) {
            calls.add(
                    value instanceof ToolCallBlock
                            ? (ToolCallBlock) value
                            : MAPPER.convertValue(value, ToolCallBlock.class));
        }
        return calls;
    }

    /**
     * Rejects duplicate call IDs and copies the maps, lists, and arrays in each call, because Kryo
     * may be unable to restore immutable ones from state.
     */
    @SuppressWarnings("unchecked")
    private static List<ToolCallBlock> validate(List<ToolCallBlock> calls) {
        HashSet<String> ids = new HashSet<>();
        List<ToolCallBlock> copies = new ArrayList<>(calls.size());
        for (ToolCallBlock call : calls) {
            if (!ids.add(call.getCallId())) {
                throw new IllegalArgumentException("Duplicate tool call ID in one request");
            }
            copies.add(
                    new ToolCallBlock(
                            call.getCallId(),
                            call.getName(),
                            (Map<String, Object>) EventAttributeUtils.snapshot(call.getInput()),
                            (Map<String, Object>)
                                    EventAttributeUtils.snapshot(call.getMetadata())));
        }
        return copies;
    }
}
