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
import org.apache.flink.api.common.state.StateTtlConfig;
import org.apache.flink.runtime.state.ttl.TtlTimeProvider;
import org.apache.flink.util.function.ThrowingRunnable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import static org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl.fullPath;

/**
 * Manages one Memory tree in Flink keyed state. For the current Flink key, each map entry stores
 * one node under its absolute path.
 *
 * <p>{@link #newView()} gives an Action a private view for execution. At commit, {@link #prepare}
 * applies the Action's recorded writes to the latest state in a private batch. The mailbox
 * publishes the batch only after both memories pass validation.
 */
public final class KeyedMemory {
    private final MapState<String, MemoryItem> state;
    private final boolean refreshOnRead;
    private final boolean mayReturnExpired;
    private final TtlTimeProvider clock;

    public KeyedMemory(MapState<String, MemoryItem> state) {
        this(state, StateTtlConfig.DISABLED);
    }

    public KeyedMemory(MapState<String, MemoryItem> state, StateTtlConfig ttl) {
        this(state, ttl, TtlTimeProvider.DEFAULT);
    }

    KeyedMemory(MapState<String, MemoryItem> state, StateTtlConfig ttl, TtlTimeProvider clock) {
        this.state = state;
        this.refreshOnRead = ttl.getUpdateType() == StateTtlConfig.UpdateType.OnReadAndWrite;
        this.mayReturnExpired =
                ttl.getStateVisibility()
                        == StateTtlConfig.StateVisibility.ReturnExpiredIfNotCleanedUp;
        this.clock = clock;
    }

    /** Creates a private view of keyed Memory that an Action retains across yields. */
    public CachedMemoryStore newView() {
        return new CachedMemoryStore(this);
    }

    // Read-based TTL requires renewing the ancestor path. When Flink can return expired
    // entries, the current parent indexes determine which children are still reachable.
    boolean checksAncestorLinks() {
        return refreshOnRead || mayReturnExpired;
    }

    boolean contains(String key) throws Exception {
        return checksAncestorLinks() ? get(key) != null : state.contains(key);
    }

    /**
     * Reads a committed node and checks its path when required by TTL. Reading from the leaf up
     * renews each parent after its child when read-based TTL is enabled.
     */
    MemoryItem get(String key) throws Exception {
        MemoryItem item = state.get(key);
        if (item == null || !checksAncestorLinks()) {
            return item;
        }
        while (!key.isEmpty()) {
            String parentKey = parentPath(key);
            MemoryItem parent = state.get(parentKey);
            if (parent == null) {
                return null;
            }
            // A read can renew the parent even if its link to this child is missing.
            // Continue to the root to renew the rest of the parent's path.
            if (!links(parent, key)) {
                item = null;
            }
            key = parentKey;
        }
        return item;
    }

    private static String parentPath(String key) {
        int i = key.lastIndexOf('.');
        return i < 0 ? "" : key.substring(0, i);
    }

    private static boolean links(MemoryItem parent, String key) {
        return parent != null
                && !parent.isValue()
                && parent.getSubKeys().contains(key.substring(key.lastIndexOf('.') + 1));
    }

    /**
     * Resolves a write against the stored tree and the Action's local changes. The returned array
     * follows the root-to-target order of {@code keys}.
     */
    MemoryItem[] readPath(String[] keys, Map<String, MemoryItem> local) throws Exception {
        MemoryItem[] nodes = new MemoryItem[keys.length];
        // A local index may contain only the Action's own changes. A committed child needs
        // its stored ancestors for the path check, even when the Action has local parents.
        boolean needParent = false;
        for (int i = keys.length - 1; i >= 0; i--) {
            if (needParent || !local.containsKey(keys[i])) {
                nodes[i] = readForWrite(keys[i]);
                needParent = checksAncestorLinks() && nodes[i] != null;
            }
        }
        // Check links from the root down before overlaying local changes. A newly created
        // parent must not make an orphaned subtree reachable again.
        if (checksAncestorLinks()) {
            for (int i = 1; i < keys.length; i++) {
                if (nodes[i] != null && !links(nodes[i - 1], keys[i])) {
                    nodes[i] = null;
                }
            }
        }
        for (int i = 0; i < keys.length; i++) {
            nodes[i] = local.getOrDefault(keys[i], nodes[i]);
        }
        return nodes;
    }

    private MemoryItem readForWrite(String key) throws Exception {
        MemoryItem item = state.get(key);
        // Flink can return an expired entry while removing it. A write may reuse only
        // nodes that remain in state after the read.
        if (mayReturnExpired && item != null && !state.contains(key)) {
            return null;
        }
        return item;
    }

    void forEachChild(
            String key,
            MemoryItem parent,
            Map<String, MemoryItem> local,
            BiConsumer<String, MemoryItem> consumer)
            throws Exception {
        // Flink uses millisecond TTL timestamps. Committed siblings read in the same
        // millisecond share one renewal of the parent path. A slow consumer can span
        // several milliseconds, so renew as the scan advances.
        long refreshed = Long.MIN_VALUE;
        for (String name : parent.getSubKeys()) {
            String path = fullPath(key, name);
            MemoryItem child = local.get(path);
            if (child == null) {
                child = state.get(path);
                if (child == null) {
                    continue;
                }
                if (refreshOnRead) {
                    long now = clock.currentTimestamp();
                    if (now != refreshed) {
                        get(key);
                        refreshed = now;
                    }
                }
            }
            consumer.accept(name, child);
        }
    }

    /**
     * Validates one Action's writes in order. Each write sees the effects of earlier writes in the
     * batch. If validation fails, the caller can discard the entire batch.
     *
     * @return the write to run after output dispatch, in the same mailbox turn with the same Flink
     *     key bound
     */
    public ThrowingRunnable<Exception> prepare(List<MemoryUpdate> updates) throws Exception {
        if (updates.isEmpty()) {
            return () -> {};
        }
        WriteBatch staged = new WriteBatch();
        MemoryObjectImpl.applyUpdates(staged, updates);
        return () -> {
            if (!staged.nodes.isEmpty()) {
                state.putAll(staged.nodes);
            }
        };
    }

    /**
     * Holds the complete nodes to publish with {@link MapState#putAll}. Heap state can return
     * shared objects, so the first edit copies the committed index and subsequent edits reuse that
     * copy. Reusing an existing object with {@code newObject} leaves its write-based TTL unchanged.
     */
    private final class WriteBatch implements MemoryStore {
        private final Map<String, MemoryItem> nodes = new HashMap<>();

        @Override
        public MemoryItem get(String key) throws Exception {
            MemoryItem item = nodes.get(key);
            return item != null ? item : KeyedMemory.this.get(key);
        }

        @Override
        public MemoryItem[] readPath(String[] keys) throws Exception {
            return KeyedMemory.this.readPath(keys, nodes);
        }

        @Override
        public void linkChild(String key, MemoryItem existing, String childName) {
            MemoryItem parent = nodes.get(key);
            if (parent == null) {
                parent = new MemoryItem();
                if (existing != null) {
                    parent.getSubKeys().addAll(existing.getSubKeys());
                }
                nodes.put(key, parent);
            }
            parent.getSubKeys().add(childName);
        }

        @Override
        public void put(String key, MemoryItem value) {
            nodes.put(key, value);
        }
    }
}
