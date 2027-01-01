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
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.api.common.state.MapState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * One Action's private view of keyed Memory, retained across suspensions. The cache holds values
 * written by the Action and the names it added to each object.
 *
 * <p>For example, writing {@code user.left} adds {@code left} to the local index for {@code user}.
 * If another Action commits {@code user.right} during a wait, enumerating {@code user} combines the
 * local names with the current committed index and sees both fields.
 */
public final class CachedMemoryStore implements MemoryStore {
    private final Map<String, MemoryItem> cache = new HashMap<>();
    private final KeyedMemory store;

    /** Creates a view for tests with TTL disabled. */
    @VisibleForTesting
    public CachedMemoryStore(MapState<String, MemoryItem> store) {
        this(new KeyedMemory(store));
    }

    CachedMemoryStore(KeyedMemory store) {
        this.store = store;
    }

    @Override
    public MemoryItem get(String key) throws Exception {
        MemoryItem local = cache.get(key);
        if (local != null) {
            return local;
        }
        return maskedByLocalValue(key) ? null : store.get(key);
    }

    @Override
    public boolean contains(String key) throws Exception {
        return cache.containsKey(key) || (!maskedByLocalValue(key) && store.contains(key));
    }

    // A local value has no children, even if another Action has committed a subtree at
    // the same path. The mailbox checks for this conflict when the Action commits.
    private boolean maskedByLocalValue(String key) {
        for (int i = key.indexOf('.'); i >= 0; i = key.indexOf('.', i + 1)) {
            MemoryItem ancestor = cache.get(key.substring(0, i));
            if (ancestor == null) {
                // Every local write includes its complete path to the root.
                return false;
            }
            if (ancestor.isValue()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public MemoryItem getWithChildIndex(String key) throws Exception {
        MemoryItem local = cache.get(key);
        if (local == null || local.isValue()) {
            return get(key);
        }
        MemoryItem committed = store.get(key);
        if (committed == null || committed.isValue() || committed.getSubKeys().isEmpty()) {
            return local;
        }
        if (local.getSubKeys().isEmpty()) {
            return committed;
        }
        // Keep the union private to this read so later enumerations see commits and expiry.
        MemoryItem merged = new MemoryItem();
        merged.getSubKeys().addAll(committed.getSubKeys());
        merged.getSubKeys().addAll(local.getSubKeys());
        return merged;
    }

    @Override
    public List<String> getFieldNames(String key) throws Exception {
        if (!store.checksAncestorLinks()) {
            return MemoryStore.super.getFieldNames(key);
        }
        List<String> names = new ArrayList<>();
        forEachField(key, (name, item) -> names.add(name));
        return names;
    }

    @Override
    public void forEachField(String key, BiConsumer<String, MemoryItem> consumer) throws Exception {
        MemoryItem parent = getWithChildIndex(key);
        if (parent != null) {
            store.forEachChild(key, parent, cache, consumer);
        }
    }

    @Override
    public MemoryItem[] readPath(String[] keys) throws Exception {
        return store.readPath(keys, cache);
    }

    @Override
    public void put(String key, MemoryItem value) {
        cache.put(key, value);
    }

    @Override
    public boolean declareObject(String key, MemoryItem existing) {
        // newObject records the object's presence for this Action. Its committed children
        // can expire independently while the Action is suspended.
        MemoryItem local = cache.get(key);
        if (local != null && !local.isValue()) {
            return false;
        }
        cache.put(key, new MemoryItem());
        return true;
    }

    @Override
    public void linkChild(String key, MemoryItem existing, String childName) {
        cache.computeIfAbsent(key, ignored -> new MemoryItem()).getSubKeys().add(childName);
    }
}
