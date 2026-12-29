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
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.vectorstores.Document;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Event representing retrieved context results. */
@Stable(since = ApiVersions.V1_0_0)
public class ContextRetrievalResponseEvent extends Event {

    public static final String EVENT_TYPE = EventType.ContextRetrievalResponseEvent;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final List<BuiltInAttribute> ATTRIBUTE_SCHEMA =
            List.of(
                    BuiltInAttribute.requiredUuid("request_id"),
                    BuiltInAttribute.required("query", String.class),
                    BuiltInAttribute.requiredList(
                            "documents",
                            "a Document or its serialized map",
                            Document.class,
                            Map.class),
                    BuiltInAttribute.optional(UserDefinedContext.ATTRIBUTE, Map.class));

    public ContextRetrievalResponseEvent(UUID requestId, String query, List<Document> documents) {
        super(EVENT_TYPE);
        setAttr("request_id", requestId);
        setAttr("query", query);
        setAttr("documents", new ArrayList<>(documents));
    }

    @JsonCreator
    public ContextRetrievalResponseEvent(
            @JsonProperty("id") UUID id,
            @JsonProperty("attributes") Map<String, Object> attributes) {
        super(id, EVENT_TYPE, normalizeAttributes(attributes));
    }

    /**
     * Reconstructs a typed ContextRetrievalResponseEvent from a base Event, deserializing nested
     * types.
     *
     * <p>Enforces the fixed cross-language schema: {@code request_id}, {@code query}, and {@code
     * documents} are required, {@code user_context} is an optional map, and no other attribute is
     * allowed; {@code query} must be a string and every {@code documents} element must be a {@link
     * Document} or its serialized map.
     *
     * @param event the base event containing context retrieval response data in attributes
     * @return a typed ContextRetrievalResponseEvent
     * @throws IllegalArgumentException if the event violates the schema
     */
    public static ContextRetrievalResponseEvent fromEvent(Event event) {
        validateAttributeSchema(EVENT_TYPE, event.getAttributes(), ATTRIBUTE_SCHEMA);
        return reconstructFrom(event, ContextRetrievalResponseEvent::new);
    }

    /**
     * Attaches application-defined data from the originating retrieval request. {@code null} omits
     * it.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public ContextRetrievalResponseEvent withUserContext(
            @Nullable Map<String, Object> userContext) {
        UserDefinedContext.set(this, userContext);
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
    public String getQuery() {
        return (String) getAttr("query");
    }

    @JsonIgnore
    @SuppressWarnings("unchecked")
    public List<Document> getDocuments() {
        return (List<Document>) getAttr("documents");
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

    @Override
    public String toString() {
        return "ContextRetrievalResponseEvent{"
                + "requestId="
                + getRequestId()
                + ", query='"
                + getQuery()
                + '\''
                + ", documents="
                + getDocuments()
                + '}';
    }

    /** Converts nested attributes back to their typed forms. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeAttributes(Map<String, Object> attributes) {
        Object rawId = attributes.get("request_id");
        if (rawId instanceof String) {
            attributes.put("request_id", UUID.fromString((String) rawId));
        }
        List<?> rawDocs = (List<?>) attributes.get("documents");
        if (rawDocs != null) {
            List<Document> documents = new ArrayList<>();
            for (Object d : rawDocs) {
                if (d instanceof Document) {
                    documents.add((Document) d);
                } else if (d instanceof Map) {
                    documents.add(MAPPER.convertValue(d, Document.class));
                }
            }
            attributes.put("documents", documents);
        }
        return attributes;
    }
}
