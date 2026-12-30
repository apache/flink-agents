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

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.annotation.Internal;

import javax.annotation.Nullable;

import java.util.UUID;

/**
 * Optional ID of the {@link ChatRequestEvent} whose tool loop issued a tool request. It is carried
 * on the request and its response, and omitted when an application sent the request directly.
 */
@Internal
final class ChatRequestId {

    static final String ATTRIBUTE = "chat_request_id";

    private ChatRequestId() {}

    static void set(Event event, @Nullable UUID chatRequestId) {
        if (chatRequestId == null) {
            event.getAttributes().remove(ATTRIBUTE);
        } else {
            event.setAttr(ATTRIBUTE, chatRequestId);
        }
    }

    /** Converts the ID of a deserialized event from its JSON string form back to a UUID. */
    static void restore(Event event) {
        Object value = event.getAttr(ATTRIBUTE);
        if (value == null) {
            set(event, null);
        } else if (value instanceof String) {
            set(event, UUID.fromString((String) value));
        }
    }

    @Nullable
    static UUID get(Event event) {
        return (UUID) event.getAttr(ATTRIBUTE);
    }
}
