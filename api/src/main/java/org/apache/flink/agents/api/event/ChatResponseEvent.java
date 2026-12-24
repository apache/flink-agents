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
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.chat.messages.ChatResult;

import javax.annotation.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Stable(since = ApiVersions.V1_0_0)
public class ChatResponseEvent extends Event {

    public static final String EVENT_TYPE = EventType.ChatResponseEvent;
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";

    private static final String REQUEST_ID = "request_id";
    private static final String STATUS = "status";
    private static final String RESPONSE = "response";
    private static final String ERROR = "error";
    private static final String RETRY_COUNT = "retry_count";
    private static final String TOTAL_RETRY_WAIT_MS = "total_retry_wait_ms";
    private static final String STRUCTURED_OUTPUT = "structured_output";
    private static final String MODEL_ROUTING = "model_routing";

    private static final List<BuiltInAttribute> ATTRIBUTE_SCHEMA =
            List.of(
                    BuiltInAttribute.requiredUntyped(REQUEST_ID),
                    BuiltInAttribute.requiredUntyped(STATUS),
                    BuiltInAttribute.optionalUntyped(RESPONSE),
                    BuiltInAttribute.optionalUntyped(ERROR),
                    BuiltInAttribute.required(RETRY_COUNT, Number.class),
                    BuiltInAttribute.required(TOTAL_RETRY_WAIT_MS, Number.class),
                    BuiltInAttribute.optionalUntyped(STRUCTURED_OUTPUT),
                    BuiltInAttribute.optional(MODEL_ROUTING, Map.class),
                    BuiltInAttribute.optional(UserDefinedContext.ATTRIBUTE, Map.class));

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ChatResponseEvent(UUID requestId, String status, ChatResult response, String error) {
        super(EVENT_TYPE);
        Objects.requireNonNull(requestId, REQUEST_ID);
        validate(status, response, error);
        setAttr(REQUEST_ID, requestId);
        setAttr(STATUS, status);
        setAttr(RESPONSE, response);
        setAttr(ERROR, error);
        setAttr(RETRY_COUNT, 0);
        setAttr(TOTAL_RETRY_WAIT_MS, 0L);
    }

    @JsonCreator
    public ChatResponseEvent(
            @JsonProperty("id") UUID id,
            @JsonProperty("attributes") Map<String, Object> attributes) {
        super(id, EVENT_TYPE, normalizeAttributes(attributes));
    }

    public static ChatResponseEvent success(UUID requestId, ChatResult response) {
        return new ChatResponseEvent(requestId, SUCCESS, response, null);
    }

    public static ChatResponseEvent failed(UUID requestId, String error) {
        return new ChatResponseEvent(requestId, FAILED, null, error);
    }

    /**
     * Reconstructs a typed ChatResponseEvent from a base Event, deserializing nested types.
     *
     * <p>Enforces the fixed cross-language schema: {@code request_id} and {@code status} are
     * required and no attribute outside the schema is allowed. The {@code request_id} UUID type and
     * the SUCCESS-with-response / FAILED-with-error consistency are enforced by {@link
     * #normalizeAttributes(Map)} in the {@code @JsonCreator} constructor invoked below.
     *
     * @param event the base event containing chat response data in attributes
     * @return a typed ChatResponseEvent
     * @throws IllegalArgumentException if the event violates the schema
     */
    public static ChatResponseEvent fromEvent(Event event) {
        validateAttributeSchema(EVENT_TYPE, event.getAttributes(), ATTRIBUTE_SCHEMA);
        return reconstructFrom(event, ChatResponseEvent::new);
    }

    /** Sets the retry count, which defaults to zero. Returns this event. */
    public ChatResponseEvent withRetryCount(int retryCount) {
        setAttr(RETRY_COUNT, retryCount);
        return this;
    }

    /** Sets the total retry wait in milliseconds, which defaults to zero. Returns this event. */
    public ChatResponseEvent withTotalRetryWaitMs(long totalRetryWaitMs) {
        setAttr(TOTAL_RETRY_WAIT_MS, totalRetryWaitMs);
        return this;
    }

    /** Sets the structured output and returns this event. */
    public ChatResponseEvent withStructuredOutput(Object value) {
        setAttr(STRUCTURED_OUTPUT, value);
        return this;
    }

    /** Sets the routing metadata and returns this event. */
    @Experimental(since = ApiVersions.V1_0_0)
    public ChatResponseEvent withRoutingMetadata(Map<String, Object> value) {
        setAttr(MODEL_ROUTING, value);
        return this;
    }

    /**
     * Attaches application-defined data from the originating chat request. {@code null} omits it.
     * The value is not derived from event attachments.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public ChatResponseEvent withUserContext(@Nullable Map<String, Object> userContext) {
        UserDefinedContext.set(this, userContext);
        return this;
    }

    @JsonIgnore
    public UUID getRequestId() {
        Object val = getAttr(REQUEST_ID);
        if (val instanceof String) {
            return UUID.fromString((String) val);
        }
        return (UUID) val;
    }

    @JsonIgnore
    public String getStatus() {
        return (String) getAttr(STATUS);
    }

    @JsonIgnore
    public boolean isSuccess() {
        return SUCCESS.equals(getStatus());
    }

    @JsonIgnore
    public boolean isFailed() {
        return FAILED.equals(getStatus());
    }

    /** Returns the result, or throws {@link ChatResponseException} if the request failed. */
    @JsonIgnore
    public ChatResult getResponse() {
        if (isFailed()) {
            throw new ChatResponseException(getRequestId(), getError());
        }
        return (ChatResult) getAttr(RESPONSE);
    }

    /** Returns the error, or throws {@link IllegalStateException} if the request succeeded. */
    @JsonIgnore
    public String getError() {
        if (!isFailed()) {
            throw new IllegalStateException("A successful chat response has no error.");
        }
        return (String) getAttr(ERROR);
    }

    @JsonIgnore
    public int getRetryCount() {
        return ((Number) getAttr(RETRY_COUNT)).intValue();
    }

    @JsonIgnore
    public long getTotalRetryWaitMs() {
        return ((Number) getAttr(TOTAL_RETRY_WAIT_MS)).longValue();
    }

    @JsonIgnore
    public Object getStructuredOutput() {
        return getAttr(STRUCTURED_OUTPUT);
    }

    /** Returns the routing metadata, or null when it is absent. */
    @JsonIgnore
    @Nullable
    @SuppressWarnings("unchecked")
    @Experimental(since = ApiVersions.V1_0_0)
    public Map<String, Object> getRoutingMetadata() {
        return (Map<String, Object>) getAttr(MODEL_ROUTING);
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

    /** Converts nested attributes back to their typed forms. */
    private static Map<String, Object> normalizeAttributes(Map<String, Object> attributes) {
        Objects.requireNonNull(attributes.get(REQUEST_ID), REQUEST_ID);
        Object rawId = attributes.get(REQUEST_ID);
        if (rawId instanceof String) {
            attributes.put(REQUEST_ID, UUID.fromString((String) rawId));
        }
        Object rawResponse = attributes.get(RESPONSE);
        if (rawResponse instanceof Map) {
            attributes.put(RESPONSE, MAPPER.convertValue(rawResponse, ChatResult.class));
        }
        if (!(attributes.get(REQUEST_ID) instanceof UUID)) {
            throw new IllegalArgumentException("request_id must be a UUID");
        }
        validate(attributes.get(STATUS), attributes.get(RESPONSE), attributes.get(ERROR));
        Object wait = attributes.get(TOTAL_RETRY_WAIT_MS);
        if (wait instanceof Number && !(wait instanceof Long)) {
            attributes.put(TOTAL_RETRY_WAIT_MS, ((Number) wait).longValue());
        }
        return attributes;
    }

    private static void validate(Object status, Object response, Object error) {
        if (SUCCESS.equals(status) && response instanceof ChatResult && error == null) {
            return;
        }
        if (FAILED.equals(status)
                && response == null
                && error instanceof String
                && !((String) error).isEmpty()) {
            return;
        }
        throw new IllegalArgumentException(
                "Chat response requires SUCCESS with response or FAILED with error.");
    }

    /** Failure received from a chat request; the original exception is stored as text only. */
    public static class ChatResponseException extends RuntimeException {
        private final UUID requestId;

        public ChatResponseException(UUID requestId, String error) {
            super(error);
            this.requestId = requestId;
        }

        public UUID getRequestId() {
            return requestId;
        }
    }
}
