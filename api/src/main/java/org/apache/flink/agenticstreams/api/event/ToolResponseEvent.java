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
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Event carrying the results of a {@link ToolRequestEvent}.
 *
 * <p>{@code responses} has exactly one entry per requested call, in request order, including calls
 * that failed before the tool ran. Each entry carries a non-empty tool name and a non-empty call ID
 * that is unique within the event.
 */
@Stable(since = ApiVersions.V1_0_0)
public class ToolResponseEvent extends Event {

    public static final String EVENT_TYPE = EventType.ToolResponseEvent;

    private static final List<BuiltInAttribute> ATTRIBUTE_SCHEMA =
            List.of(
                    BuiltInAttribute.requiredUuid("request_id"),
                    BuiltInAttribute.requiredList(
                            "responses", "a tool response", Map.class, ToolResponse.class),
                    BuiltInAttribute.optional(UserDefinedContext.ATTRIBUTE, Map.class),
                    BuiltInAttribute.optionalUuid(ChatRequestId.ATTRIBUTE));

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public ToolResponseEvent(UUID requestId, List<ToolResponse> responses) {
        super(EVENT_TYPE);
        setAttr("request_id", requestId);
        setAttr("responses", validate(responses));
    }

    @JsonCreator
    public ToolResponseEvent(
            @JsonProperty("id") UUID id,
            @JsonProperty("attributes") Map<String, Object> attributes) {
        super(id, EVENT_TYPE, normalizeAttributes(attributes));
        ChatRequestId.restore(this);
    }

    /**
     * Reconstructs a typed ToolResponseEvent from a base Event, deserializing nested types.
     *
     * @param event the base event containing tool response data in attributes
     * @return a typed ToolResponseEvent
     */
    public static ToolResponseEvent fromEvent(Event event) {
        validateAttributeSchema(EVENT_TYPE, event.getAttributes(), ATTRIBUTE_SCHEMA);
        return reconstructFrom(event, ToolResponseEvent::new);
    }

    /**
     * Attaches application-defined data from the originating tool request. {@code null} omits it.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public ToolResponseEvent withUserContext(@Nullable Map<String, Object> userContext) {
        UserDefinedContext.set(this, userContext);
        return this;
    }

    /** Attaches the originating request's chat request ID. Set by the framework. */
    @Internal
    public ToolResponseEvent withChatRequestId(@Nullable UUID chatRequestId) {
        ChatRequestId.set(this, chatRequestId);
        return this;
    }

    @JsonIgnore
    public UUID getRequestId() {
        Object val = getAttr("request_id");
        if (val instanceof String) {
            return UUID.fromString((String) val);
        }
        return (UUID) val;
    }

    /** Returns one response per requested call, in request order. */
    @JsonIgnore
    @SuppressWarnings("unchecked")
    public List<ToolResponse> getResponses() {
        return Collections.unmodifiableList((List<ToolResponse>) getAttr("responses"));
    }

    /**
     * Returns the originating request's application-defined data, or {@code null} when it was
     * omitted.
     */
    @JsonIgnore
    @Nullable
    @Experimental(since = ApiVersions.V1_0_0)
    public Map<String, Object> getUserContext() {
        return UserDefinedContext.get(this);
    }

    /**
     * Returns the ID of the {@link ChatRequestEvent} whose tool loop issued the originating
     * request, or {@code null} when an application sent it directly.
     */
    @JsonIgnore
    @Nullable
    @Experimental(since = ApiVersions.V1_0_0)
    public UUID getChatRequestId() {
        return ChatRequestId.get(this);
    }

    @Override
    public String toString() {
        return "ToolResponseEvent{"
                + "requestId="
                + getRequestId()
                + ", responses="
                + getResponses()
                + '}';
    }

    /** Converts nested attributes back to their typed forms. */
    private static Map<String, Object> normalizeAttributes(Map<String, Object> attributes) {
        Object rawId = attributes.get("request_id");
        if (rawId instanceof String) {
            attributes.put("request_id", UUID.fromString((String) rawId));
        }
        List<ToolResponse> responses = new ArrayList<>();
        for (Object value : (List<?>) attributes.get("responses")) {
            if (value instanceof Map) {
                requireString((Map<?, ?>) value, "call_id");
                requireString((Map<?, ?>) value, "tool_name");
            }
            responses.add(
                    value instanceof ToolResponse
                            ? (ToolResponse) value
                            : MAPPER.convertValue(value, ToolResponse.class));
        }
        attributes.put("responses", validate(responses));
        return attributes;
    }

    private static List<ToolResponse> validate(List<ToolResponse> responses) {
        Set<String> ids = new HashSet<>();
        for (ToolResponse response : responses) {
            requireNonEmpty(response.getCallId(), "call_id");
            requireNonEmpty(response.getToolName(), "tool_name");
            if (!ids.add(response.getCallId())) {
                throw new IllegalArgumentException("Duplicate tool call ID in one response event");
            }
        }
        // A mutable copy, because Kryo restores collections by adding entries.
        return new ArrayList<>(responses);
    }

    /** Rejects other types explicitly, because Jackson would convert a number to a string. */
    private static void requireString(Map<?, ?> response, String field) {
        Object value = response.get(field);
        if (value != null && !(value instanceof String)) {
            throw new IllegalArgumentException("Tool response " + field + " must be a string");
        }
    }

    private static void requireNonEmpty(String value, String field) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Tool response " + field + " must not be empty");
        }
    }
}
