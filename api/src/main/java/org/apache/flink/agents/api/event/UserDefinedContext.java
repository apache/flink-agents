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

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.annotation.Internal;

import javax.annotation.Nullable;

import java.util.Map;

/**
 * Optional application-defined data carried on a built-in request and propagated to its response.
 *
 * <p>The map is not interpreted and is not injected into prompts, tool arguments, or queries. It is
 * omitted when absent so existing events keep their serialized shape. The attribute follows the
 * same JSON rules as other event attributes; this class only detaches mutable inputs.
 *
 * <p>Maps, lists, and arrays, including nested ones, are copied when attached. A later change to
 * the caller's object does not change an event that already holds the value. Other values are
 * stored as given.
 */
@Internal
final class UserDefinedContext {

    static final String ATTRIBUTE = "user_context";

    private UserDefinedContext() {}

    static void set(Event event, @Nullable Map<String, Object> userContext) {
        if (userContext == null) {
            event.getAttributes().remove(ATTRIBUTE);
        } else {
            event.setAttr(ATTRIBUTE, EventAttributeUtils.snapshot(userContext));
        }
    }

    @Nullable
    @SuppressWarnings("unchecked")
    static Map<String, Object> get(Event event) {
        return (Map<String, Object>) event.getAttr(ATTRIBUTE);
    }
}
