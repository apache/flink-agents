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
import org.apache.flink.agenticstreams.api.decision.DecisionRequest;
import org.apache.flink.agenticstreams.api.utils.JsonValueCopy;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Requests a decision from a registered DecisionModel setup resource. */
@Experimental(since = ApiVersions.V1_0_0)
public class DecisionRequestEvent extends Event {
    public static final String EVENT_TYPE = EventType.DecisionRequestEvent;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<BuiltInAttribute> ATTRIBUTE_SCHEMA =
            List.of(
                    BuiltInAttribute.required("model", String.class),
                    BuiltInAttribute.requiredUntyped("request"),
                    BuiltInAttribute.optionalUntyped("request_params"),
                    BuiltInAttribute.optional(UserDefinedContext.ATTRIBUTE, Map.class));

    /** The model is the registered resource name, not a provider model identifier. */
    public DecisionRequestEvent(String model, DecisionRequest request) {
        super(EVENT_TYPE);
        setAttr("model", Objects.requireNonNull(model, "model"));
        setAttr("request", Objects.requireNonNull(request, "request"));
        setAttr("request_params", normalizeRequestParams(null));
    }

    @JsonCreator
    public DecisionRequestEvent(
            @JsonProperty("id") UUID id,
            @JsonProperty("attributes") Map<String, Object> attributes) {
        super(id, EVENT_TYPE, normalizeAttributes(attributes));
    }

    /** Restores the typed request while preserving event identity, lineage and attachments. */
    public static DecisionRequestEvent fromEvent(Event event) {
        validateAttributeSchema(EVENT_TYPE, event.getAttributes(), ATTRIBUTE_SCHEMA);
        return reconstructFrom(event, DecisionRequestEvent::new);
    }

    /**
     * Sets provider-specific parameters for this call. {@code null} resets them to an empty map.
     * Returns this event.
     */
    public DecisionRequestEvent withRequestParams(@Nullable Map<String, Object> requestParams) {
        setAttr("request_params", normalizeRequestParams(requestParams));
        return this;
    }

    /**
     * Sets application-defined data propagated to the response. {@code null} omits it. Returns this
     * event.
     */
    public DecisionRequestEvent withUserContext(@Nullable Map<String, Object> userContext) {
        UserDefinedContext.set(this, userContext);
        return this;
    }

    @JsonIgnore
    public String getModel() {
        return (String) getAttr("model");
    }

    @JsonIgnore
    public DecisionRequest getRequest() {
        return (DecisionRequest) getAttr("request");
    }

    /** Returns a read-only map. Copy nested parameter values before modifying them. */
    @JsonIgnore
    public Map<String, Object> getRequestParams() {
        Map<String, Object> params = (Map<String, Object>) getAttr("request_params");
        return params == null ? Collections.emptyMap() : Collections.unmodifiableMap(params);
    }

    /**
     * Returns application-defined data to propagate to the matching response, or {@code null} when
     * this request omitted it. The map is not added to the decision request or {@code
     * request_params}.
     */
    @JsonIgnore
    @Nullable
    public Map<String, Object> getUserContext() {
        return UserDefinedContext.get(this);
    }

    private static Map<String, Object> normalizeAttributes(Map<String, Object> attributes) {
        attributes = new HashMap<>(attributes);
        Object request = attributes.get("request");
        if (request instanceof Map) {
            request = MAPPER.convertValue(request, DecisionRequest.class);
            attributes.put("request", request);
        }
        if (!(request instanceof DecisionRequest)) {
            throw new IllegalArgumentException(
                    "request must be a DecisionRequest or its serialized map");
        }
        attributes.put("request_params", normalizeRequestParams(attributes.get("request_params")));
        return attributes;
    }

    private static Map<String, Object> normalizeRequestParams(@Nullable Object requestParams) {
        if (requestParams == null) {
            return new HashMap<>();
        }
        if (!(requestParams instanceof Map)) {
            throw new IllegalArgumentException("request_params must be a JSON object");
        }
        return (Map<String, Object>) JsonValueCopy.copy(requestParams, "request_params", false);
    }
}
