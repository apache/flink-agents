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
import org.apache.flink.agents.api.EventType;
import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.tools.ToolResponse;

import javax.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Event representing a result from tool call */
@Stable(since = ApiVersions.V1_0_0)
public class ToolResponseEvent extends Event {

    public static final String EVENT_TYPE = EventType.ToolResponseEvent;

    private static final List<BuiltInAttribute> ATTRIBUTE_SCHEMA =
            List.of(
                    BuiltInAttribute.requiredUuid("request_id"),
                    BuiltInAttribute.required("responses", Map.class),
                    BuiltInAttribute.optional("success", Map.class),
                    BuiltInAttribute.optional("error", Map.class),
                    BuiltInAttribute.optional(UserDefinedContext.ATTRIBUTE, Map.class),
                    BuiltInAttribute.optionalUuid(ChatRequestId.ATTRIBUTE));

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public ToolResponseEvent(
            UUID requestId,
            Map<String, ToolResponse> responses,
            Map<String, Boolean> success,
            Map<String, String> error) {
        super(EVENT_TYPE);
        setAttr("request_id", requestId);
        // Kryo restores maps by adding entries; older versions cannot restore Map.of().
        setAttr("responses", copyOf(responses));
        setAttr("success", copyOf(success));
        setAttr("error", copyOf(error));
    }

    private static <T> Map<String, T> copyOf(@Nullable Map<String, T> map) {
        return map == null ? null : new LinkedHashMap<>(map);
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
     * Per-call success and error maps are independent of this value.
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

    @JsonIgnore
    @SuppressWarnings("unchecked")
    public Map<String, ToolResponse> getResponses() {
        return (Map<String, ToolResponse>) getAttr("responses");
    }

    @JsonIgnore
    @SuppressWarnings("unchecked")
    public Map<String, Boolean> getSuccess() {
        return (Map<String, Boolean>) getAttr("success");
    }

    @JsonIgnore
    @SuppressWarnings("unchecked")
    public Map<String, String> getError() {
        return (Map<String, String>) getAttr("error");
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
                + ", response="
                + getResponses()
                + ", success="
                + getAttr("success")
                + '}';
    }

    /** Converts nested attributes back to their typed forms. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeAttributes(Map<String, Object> attributes) {
        Object rawId = attributes.get("request_id");
        if (rawId instanceof String) {
            attributes.put("request_id", UUID.fromString((String) rawId));
        }
        Map<String, ?> rawResponses = (Map<String, ?>) attributes.get("responses");
        if (rawResponses != null) {
            Object rawSuccess = attributes.get("success");
            Map<?, ?> success = rawSuccess instanceof Map ? (Map<?, ?>) rawSuccess : Map.of();
            Map<String, ToolResponse> responses = new LinkedHashMap<>();
            for (Map.Entry<String, ?> entry : rawResponses.entrySet()) {
                Object v = entry.getValue();
                if (v instanceof ToolResponse) {
                    responses.put(entry.getKey(), (ToolResponse) v);
                } else if (v instanceof Map) {
                    responses.put(entry.getKey(), MAPPER.convertValue(v, ToolResponse.class));
                } else if (Boolean.FALSE.equals(success.get(entry.getKey()))) {
                    // The Python runtime records a failed call as the text it shows the model in
                    // `responses`, with `success` false and the diagnostic in `error`. Keep that
                    // text as the error so Java consumers show the model the same thing.
                    responses.put(entry.getKey(), ToolResponse.error(String.valueOf(v)));
                } else {
                    responses.put(
                            entry.getKey(),
                            ToolResponse.text(
                                    v instanceof String
                                            ? (String) v
                                            : MAPPER.valueToTree(v).toString()));
                }
            }
            attributes.put("responses", responses);
        }
        return attributes;
    }
}
