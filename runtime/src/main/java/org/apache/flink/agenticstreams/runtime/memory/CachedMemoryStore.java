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

import org.apache.flink.agenticstreams.api.context.MemoryUpdate;
import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl.MemoryItem;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.util.function.ThrowingRunnable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * An Action reads its local writes first and falls through to keyed state for other paths.
 *
 * <p>The Action retains its view across suspensions. At commit, the mailbox builds a fresh view so
 * each write sees the effects of earlier commits, including changes to shared parent indexes.
 */
public final class CachedMemoryStore implements MemoryStore {
    private final Map<String, MemoryItem> cache = new HashMap<>();
    private final MapState<String, MemoryItem> store;

    public CachedMemoryStore(MapState<String, MemoryItem> store) {
        this.store = store;
    }

    @Override
    public MemoryItem get(String key) throws Exception {
        MemoryItem local = cache.get(key);
        return local != null ? local : store.get(key);
    }

    @Override
    public MemoryItem writableParent(String key, MemoryItem parent) {
        if (cache.containsKey(key)) {
            return parent;
        }

        // Heap state can return a shared object. The first edit takes ownership of its index,
        // and subsequent writes to siblings share the local copy.
        MemoryItem copy = new MemoryItem();
        copy.getSubKeys().addAll(parent.getSubKeys());
        return copy;
    }

    @Override
    public void put(String key, MemoryItem value) {
        cache.put(key, value);
    }

    @Override
    public boolean contains(String key) throws Exception {
        return cache.containsKey(key) || store.contains(key);
    }

    /**
     * Applies one Action's updates in a private view of the current key. A validation failure
     * discards the whole view, including writes that preceded the conflict.
     *
     * <p>The caller runs the returned write in the same mailbox turn, after validating both
     * memories and dispatching output. The key must remain bound throughout.
     *
     * @param store the current key's Sensory or Short-Term Memory
     * @param updates operations in the order recorded by the Action
     * @return the prepared write, or a no-op for an empty journal
     * @throws Exception if a state read fails or a write conflicts with the committed tree
     */
    public static ThrowingRunnable<Exception> prepare(
            MapState<String, MemoryItem> store, List<MemoryUpdate> updates) throws Exception {
        if (updates.isEmpty()) {
            return () -> {};
        }
        CachedMemoryStore staged = new CachedMemoryStore(store);
        MemoryObjectImpl.applyUpdates(staged, updates);
        return () -> store.putAll(staged.cache);
    }
}
