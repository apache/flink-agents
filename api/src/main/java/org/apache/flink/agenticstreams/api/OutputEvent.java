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

package org.apache.flink.agenticstreams.api;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Event representing a result from agent. By generating an OutputEvent, actions can emit output
 * data. Attachments are only supported on events passed between actions and cannot be carried by an
 * OutputEvent.
 */
@Stable(since = ApiVersions.V1_0_0)
public class OutputEvent extends Event {

    public static final String EVENT_TYPE = EventType.OutputEvent;

    private static final List<BuiltInAttribute> ATTRIBUTE_SCHEMA =
            List.of(BuiltInAttribute.requiredUntyped("output"));

    public OutputEvent(Object output) {
        super(EVENT_TYPE);
        setAttr("output", output);
    }

    @JsonCreator
    public OutputEvent(
            @JsonProperty("id") UUID id,
            @JsonProperty("attributes") Map<String, Object> attributes) {
        super(id, EVENT_TYPE, attributes);
    }

    /**
     * Reconstructs a typed OutputEvent from a base Event.
     *
     * @param event the base event containing the output data in attributes
     * @return a typed OutputEvent
     * @throws IllegalArgumentException if the source Event carries attachments, or does not carry
     *     exactly the {@code output} attribute
     */
    public static OutputEvent fromEvent(Event event) {
        if (!event.getAttachments().isEmpty()) {
            throw new IllegalArgumentException("OutputEvent cannot carry attachments.");
        }
        validateAttributeSchema(EVENT_TYPE, event.getAttributes(), ATTRIBUTE_SCHEMA);
        return reconstructFrom(event, OutputEvent::new);
    }

    @JsonIgnore
    public Object getOutput() {
        return getAttr("output");
    }
}
