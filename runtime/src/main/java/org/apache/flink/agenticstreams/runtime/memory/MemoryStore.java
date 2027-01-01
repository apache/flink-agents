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
package org.apache.flink.agenticstreams.runtime.memory;

import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl.MemoryItem;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

import static org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl.fullPath;

/**
 * A view of a Memory tree. Each key is an absolute path, such as {@code user.city}. The empty path
 * identifies the root. An object indexes its immediate children by name.
 *
 * <p>For keyed Memory, each Action has a private execution view. At commit, {@link KeyedMemory}
 * validates its writes in a separate view of the latest state. Actions in a subgraph with a {@link
 * MemoryScope} share the stores for that invocation.
 */
public interface MemoryStore {
    /**
     * Looks up a node for a type or value check. An object's child index may contain only local
     * changes. Use {@link #getWithChildIndex} when copying an object with its child names.
     */
    MemoryItem get(String key) throws Exception;

    /**
     * Returns the node with all child names indexed in this view. A name can outlive its child
     * under TTL. Use {@link #getFieldNames} or {@link #forEachField} to enumerate visible fields.
     */
    default MemoryItem getWithChildIndex(String key) throws Exception {
        return get(key);
    }

    /**
     * Check if a MemoryItem exists by key.
     *
     * @param key the key of the MemoryItem
     * @return true if the MemoryItem exists, false otherwise
     */
    default boolean contains(String key) throws Exception {
        return get(key) != null;
    }

    /** Returns the names of visible children without requiring a copy of each child's value. */
    default List<String> getFieldNames(String key) throws Exception {
        List<String> names = new ArrayList<>();
        MemoryItem parent = getWithChildIndex(key);
        if (parent != null) {
            for (String name : parent.getSubKeys()) {
                if (contains(fullPath(key, name))) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /** Visits each visible child with its value or object node. */
    default void forEachField(String key, BiConsumer<String, MemoryItem> consumer)
            throws Exception {
        MemoryItem parent = getWithChildIndex(key);
        if (parent != null) {
            for (String name : parent.getSubKeys()) {
                MemoryItem child = get(fullPath(key, name));
                if (child != null) {
                    consumer.accept(name, child);
                }
            }
        }
    }

    /**
     * Resolves the nodes needed to validate a write. For {@code user.city}, the keys are {@code
     * ""}, {@code "user"} and {@code "user.city"}. The result has one entry per key in the same
     * order, with {@code null} for each missing node.
     */
    default MemoryItem[] readPath(String[] keys) throws Exception {
        MemoryItem[] nodes = new MemoryItem[keys.length];
        for (int i = 0; i < keys.length; i++) {
            nodes[i] = get(keys[i]);
        }
        return nodes;
    }

    /**
     * Put a MemoryItem by key.
     *
     * @param key the key of the MemoryItem
     * @param value the MemoryItem
     */
    void put(String key, MemoryItem value) throws Exception;

    /**
     * Declares an object after type validation. Returns true if the caller must link the object
     * into its ancestor indexes. An Action can declare a committed object locally to keep it
     * visible if the stored entry expires during a wait.
     */
    default boolean declareObject(String key, MemoryItem existing) throws Exception {
        if (existing != null && !existing.isValue()) {
            return false;
        }
        put(key, new MemoryItem());
        return true;
    }

    /**
     * Adds an immediate child to the object at {@code key}, creating the object if absent. {@code
     * existing} is the parent returned by {@link #readPath}, or null. It may belong to shared keyed
     * state, so the store must make the change in an index it owns.
     */
    void linkChild(String key, MemoryItem existing, String childName);
}
