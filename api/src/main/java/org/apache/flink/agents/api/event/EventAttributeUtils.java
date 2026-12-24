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

import org.apache.flink.agents.api.annotation.Internal;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Copies nested event attributes into checkpoint-friendly collections. */
@Internal
final class EventAttributeUtils {
    private EventAttributeUtils() {}

    /**
     * Returns a detached copy of {@code value}. Maps, lists, and arrays are copied recursively so
     * the event does not share the caller's mutable structure.
     */
    static Object snapshot(Object value) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(snapshot(entry.getKey()), snapshot(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(snapshot(item));
            }
            return copy;
        }
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            Class<?> component = value.getClass().getComponentType();
            Object copy = Array.newInstance(component, length);
            if (component.isPrimitive()) {
                System.arraycopy(value, 0, copy, 0, length);
                return copy;
            }
            for (int i = 0; i < length; i++) {
                Object item = snapshot(Array.get(value, i));
                // A detached collection may no longer fit a concrete array such as LinkedList[].
                if (item != null && !component.isInstance(item)) {
                    Object[] widened = new Object[length];
                    System.arraycopy(copy, 0, widened, 0, i);
                    copy = widened;
                    component = Object.class;
                }
                Array.set(copy, i, item);
            }
            return copy;
        }
        return value;
    }
}
