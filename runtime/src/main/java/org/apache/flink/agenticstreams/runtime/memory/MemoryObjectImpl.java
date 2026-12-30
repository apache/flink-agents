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

import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.context.MemoryRef;
import org.apache.flink.agenticstreams.api.context.MemoryUpdate;
import org.apache.flink.agenticstreams.api.context.MemoryUpdate.Operation;

import javax.annotation.Nullable;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A view rooted at one absolute path in Sensory or Short-Term Memory.
 *
 * <p>Nested views share the Action's store and journals. A direct lookup reads the node at its full
 * path. Enumeration starts from the parent node's immediate child names, so a write must maintain
 * the index at every level of the path.
 */
public class MemoryObjectImpl implements MemoryObject {

    private enum ItemType {
        OBJECT,
        VALUE
    }

    public static final String ROOT_KEY = "";
    private static final String SEPARATOR = ".";

    private final MemoryType type;

    private final MemoryStore store;
    private final List<MemoryUpdate> memoryUpdates;
    @Nullable private final List<MemoryValueObservation> memoryReads;
    private final String prefix;
    private final Runnable mailboxThreadChecker;

    public MemoryObjectImpl(
            MemoryType type, MemoryStore store, String prefix, List<MemoryUpdate> memoryUpdates) {
        this(type, store, prefix, () -> {}, memoryUpdates, null);
    }

    public MemoryObjectImpl(
            MemoryType type,
            MemoryStore store,
            String prefix,
            Runnable mailboxThreadChecker,
            List<MemoryUpdate> memoryUpdates,
            @Nullable List<MemoryValueObservation> memoryReads) {
        this.type = type;
        this.store = store;
        this.prefix = prefix;
        this.mailboxThreadChecker = mailboxThreadChecker;
        this.memoryUpdates = memoryUpdates;
        this.memoryReads = memoryReads;
    }

    @Override
    public MemoryObject get(String path) throws Exception {
        return getByAbsolutePath(type, fullPath(prefix, path));
    }

    @Override
    public MemoryObject get(MemoryRef ref) throws Exception {
        return getByAbsolutePath(ref.getType(), ref.getPath());
    }

    /** Reads an absolute path using the memory type name passed by the Python bridge. */
    public MemoryObject getByAbsolutePath(String memoryTypeName, String absPath) throws Exception {
        return getByAbsolutePath(MemoryType.valueOf(memoryTypeName), absPath);
    }

    private MemoryObject getByAbsolutePath(MemoryType memoryType, String absPath) throws Exception {
        mailboxThreadChecker.run();
        if (type != memoryType) {
            throw new IllegalArgumentException(
                    "Cannot read a " + memoryType + " MemoryRef from " + type + " memory.");
        }
        return exists(absPath) ? view(absPath) : null;
    }

    private MemoryObjectImpl view(String absPath) {
        return new MemoryObjectImpl(
                type, store, absPath, mailboxThreadChecker, memoryUpdates, memoryReads);
    }

    // The root exists logically even when the store has no entries.
    private boolean exists(String absPath) throws Exception {
        return ROOT_KEY.equals(absPath) || store.contains(absPath);
    }

    @Override
    public MemoryRef set(String path, Object value) throws Exception {
        mailboxThreadChecker.run();
        String absPath = fullPath(prefix, path);
        write(new MemoryUpdate(absPath, value));
        return MemoryRef.create(type, absPath);
    }

    @Override
    public MemoryObject newObject(String path, boolean overwrite) throws Exception {
        mailboxThreadChecker.run();
        String absPath = fullPath(prefix, path);
        write(MemoryUpdate.newObject(absPath, overwrite));
        return view(absPath);
    }

    /**
     * Record only successful local operations. An Action may catch a rejected write and continue.
     */
    private void write(MemoryUpdate update) throws Exception {
        apply(store, update);
        memoryUpdates.add(update);
    }

    @Override
    public boolean isExist(String path) {
        mailboxThreadChecker.run();
        try {
            return exists(fullPath(prefix, path));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public List<String> getFieldNames() throws Exception {
        mailboxThreadChecker.run();
        Set<String> candidates = indexedFieldNames();
        if (type == MemoryType.SENSORY) {
            // Sensory fields share the parent's lifetime, so the index alone is sufficient.
            return new ArrayList<>(candidates);
        }
        List<String> names = new ArrayList<>();
        for (String name : candidates) {
            if (store.contains(fullPath(prefix, name))) {
                names.add(name);
            }
        }
        return names;
    }

    @Override
    public Map<String, Object> getFields() throws Exception {
        mailboxThreadChecker.run();
        Map<String, Object> result = new HashMap<>();
        for (String name : indexedFieldNames()) {
            String absPath = fullPath(prefix, name);
            MemoryItem memItem = store.get(absPath);
            if (memItem == null) {
                continue;
            }
            if (memItem.getType() == ItemType.OBJECT) {
                result.put(name, "NestedObject");
            } else {
                result.put(name, memItem.getValue());
                recordValueRead(absPath, memItem.getValue());
            }
        }
        return result;
    }

    /** A short-term memory field can expire while its name is still in the parent index. */
    private Set<String> indexedFieldNames() throws Exception {
        MemoryItem parent = store.get(prefix);
        return parent == null ? Collections.emptySet() : parent.getSubKeys();
    }

    @Override
    public boolean isNestedObject() throws Exception {
        mailboxThreadChecker.run();
        MemoryItem memItem = store.get(prefix);
        return ROOT_KEY.equals(prefix) || (memItem != null && memItem.getType() == ItemType.OBJECT);
    }

    @Override
    public Object getValue() throws Exception {
        mailboxThreadChecker.run();
        MemoryItem memItem = store.get(prefix);
        if (memItem != null && memItem.getType() == ItemType.VALUE) {
            recordValueRead(prefix, memItem.getValue());
            return memItem.getValue();
        }
        return null;
    }

    private void recordValueRead(String path, Object value) {
        if (memoryReads != null) {
            memoryReads.add(new MemoryValueObservation(path, value));
        }
    }

    private static String fullPath(String prefix, String path) {
        return prefix.isEmpty() ? path : prefix + SEPARATOR + path;
    }

    /**
     * Applies writes in their original order to a fresh commit view or a recovering call's local
     * store. Each write sees the effects of the preceding writes. Only calls through the Action API
     * contribute to the journal and generate observations.
     *
     * @param store destination view for one kind of Memory
     * @param updates writes with absolute paths, including the original object overwrite policy
     * @throws Exception if a state access fails or a write conflicts with the tree in this view
     */
    public static void applyUpdates(MemoryStore store, List<MemoryUpdate> updates)
            throws Exception {
        for (MemoryUpdate update : updates) {
            apply(store, update);
        }
    }

    /**
     * Applies the same structural rules during execution, commit and recovery. Resolve all
     * ancestors and validate the target before modifying any index. A rejected write must leave no
     * intermediate objects or child names behind.
     */
    private static void apply(MemoryStore store, MemoryUpdate update) throws Exception {
        String absPath = update.getPath();
        // A trailing separator also denotes an empty field name.
        String[] parts = absPath.split("\\.", -1);
        for (String part : parts) {
            if (part.isEmpty()) {
                throw new IllegalArgumentException(
                        "Cannot write field '" + absPath + "': path has an empty component.");
            }
        }

        // Each field name belongs to the index of its immediate parent. Retain the nodes
        // during validation so updating their indexes requires a single lookup per path.
        String[] parentPaths = new String[parts.length];
        MemoryItem[] parents = new MemoryItem[parts.length];
        String parentPath = ROOT_KEY;
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                parentPath = fullPath(parentPath, parts[i - 1]);
            }
            MemoryItem parent = store.get(parentPath);
            if (parent != null && parent.isValue()) {
                throw new IllegalArgumentException(
                        "Cannot write field '"
                                + absPath
                                + "': '"
                                + parentPath
                                + "' exists but is not an object.");
            }
            parentPaths[i] = parentPath;
            parents[i] = parent;
        }

        writeTarget(store, update);
        for (int i = 0; i < parts.length; i++) {
            MemoryItem parent =
                    parents[i] == null
                            ? new MemoryItem()
                            : store.writableParent(parentPaths[i], parents[i]);
            parent.getSubKeys().add(parts[i]);
            store.put(parentPaths[i], parent);
        }
    }

    /**
     * A value write, even one carrying null, requires a leaf. Both object operations preserve an
     * existing subtree. The overwrite flag only permits replacing a value at the target itself.
     */
    private static void writeTarget(MemoryStore store, MemoryUpdate update) throws Exception {
        String absPath = update.getPath();
        MemoryItem existing = store.get(absPath);
        if (update.getOperation() == Operation.SET_VALUE) {
            if (existing != null && !existing.isValue()) {
                throw new IllegalArgumentException(
                        "Cannot overwrite object with value: " + absPath);
            }
            store.put(absPath, new MemoryItem(update.getValue()));
            return;
        }

        if (existing != null) {
            if (!existing.isValue()) {
                return;
            }
            if (update.getOperation() != Operation.NEW_OBJECT_OVERWRITE) {
                throw new IllegalArgumentException(
                        "Field '" + absPath + "' exists but is not an object.");
            }
        }
        store.put(absPath, new MemoryItem());
    }

    /**
     * One entry in the flat path map. Objects own a mutable index of immediate child names. A leaf
     * can hold null, so its type distinguishes it from an object and from a missing entry.
     */
    public static final class MemoryItem implements Serializable {
        private final ItemType type;
        private final Object value;
        private final Set<String> subKeys;

        // if the field stores a primitive value
        MemoryItem(Object value) {
            this.type = ItemType.VALUE;
            this.value = value;
            this.subKeys = Collections.emptySet();
        }

        // if the field represents a nested object
        MemoryItem() {
            this.type = ItemType.OBJECT;
            this.value = null;
            this.subKeys = new HashSet<>();
        }

        public ItemType getType() {
            return type;
        }

        public boolean isValue() {
            return type == ItemType.VALUE;
        }

        public Object getValue() {
            return value;
        }

        public Set<String> getSubKeys() {
            return subKeys;
        }
    }
}
