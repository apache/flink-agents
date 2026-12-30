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

import javax.annotation.Nullable;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
            MemoryType type, MemoryStore store, String prefix, List<MemoryUpdate> memoryUpdates)
            throws Exception {
        this(type, store, prefix, () -> {}, memoryUpdates, null);
    }

    public MemoryObjectImpl(
            MemoryType type,
            MemoryStore store,
            String prefix,
            Runnable mailboxThreadChecker,
            List<MemoryUpdate> memoryUpdates,
            @Nullable List<MemoryValueObservation> memoryReads)
            throws Exception {
        this.type = type;
        this.store = store;
        this.prefix = prefix;
        this.mailboxThreadChecker = mailboxThreadChecker;
        if (!store.contains(ROOT_KEY)) {
            store.put(ROOT_KEY, new MemoryItem());
        }
        this.memoryUpdates = memoryUpdates;
        this.memoryReads = memoryReads;
    }

    @Override
    public MemoryObject get(String path) throws Exception {
        return getByAbsolutePath(type, fullPath(path));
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
        if (store.contains(absPath)) {
            return new MemoryObjectImpl(
                    type, store, absPath, mailboxThreadChecker, memoryUpdates, memoryReads);
        }
        return null;
    }

    @Override
    public MemoryRef set(String path, Object value) throws Exception {
        mailboxThreadChecker.run();
        String absPath = fullPath(path);
        String[] parts = checkWritePath(absPath);
        fillParents(parts);

        String parent =
                absPath.contains(SEPARATOR)
                        ? absPath.substring(0, absPath.lastIndexOf(SEPARATOR))
                        : ROOT_KEY;
        MemoryItem parentItem = store.get(parent);
        parentItem.getSubKeys().add(parts[parts.length - 1]);
        store.put(parent, parentItem);

        MemoryItem existing = store.get(absPath);
        if (existing != null && existing.getType() == ItemType.OBJECT) {
            throw new IllegalArgumentException("Cannot overwrite object with value: " + absPath);
        }

        MemoryItem val = new MemoryItem(value);
        store.put(absPath, val);
        memoryUpdates.add(new MemoryUpdate(absPath, value));

        return MemoryRef.create(type, absPath);
    }

    @Override
    public MemoryObject newObject(String path, boolean overwrite) throws Exception {
        mailboxThreadChecker.run();
        String absPath = fullPath(path);
        String[] parts = checkWritePath(absPath);
        fillParents(parts);

        if (store.contains(absPath)) {
            MemoryItem existing = store.get(absPath);
            if (existing.getType() != ItemType.OBJECT) {
                if (!overwrite) {
                    throw new IllegalArgumentException(
                            "Field '" + absPath + "' exists but is not an object.");
                }
                store.put(absPath, new MemoryItem());
            }
        } else {
            store.put(absPath, new MemoryItem());
        }
        memoryUpdates.add(new MemoryUpdate(absPath, null, true));

        String parent =
                absPath.contains(SEPARATOR)
                        ? absPath.substring(0, absPath.lastIndexOf(SEPARATOR))
                        : ROOT_KEY;
        MemoryItem parentItem = store.get(parent);
        parentItem.getSubKeys().add(parts[parts.length - 1]);
        store.put(parent, parentItem);

        return new MemoryObjectImpl(
                type, store, absPath, mailboxThreadChecker, memoryUpdates, memoryReads);
    }

    @Override
    public boolean isExist(String path) {
        mailboxThreadChecker.run();
        try {
            return store.contains(fullPath(path));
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
            if (store.contains(fullPath(name))) {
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
            String absPath = fullPath(name);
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
        return memItem != null && memItem.getType() == ItemType.OBJECT;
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

    private String fullPath(String path) {
        return (prefix.isEmpty() ? path : prefix + SEPARATOR + path);
    }

    /**
     * Splits a write path into its components and rejects a path that has an empty component
     * (leading, trailing or doubled separator) or runs through a field that holds a value. Must run
     * before any mutation, so that a rejected write leaves neither intermediate nodes nor a
     * recorded update behind.
     */
    private String[] checkWritePath(String absPath) throws Exception {
        // Keep trailing empty components, so that every component is checked.
        String[] parts = absPath.split("\\.", -1);
        for (String part : parts) {
            if (part.isEmpty()) {
                throw new IllegalArgumentException(
                        "Cannot write field '" + absPath + "': path has an empty component.");
            }
        }

        StringBuilder path = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) path.append(SEPARATOR);
            path.append(parts[i]);

            MemoryItem ancestor = store.get(path.toString());
            if (ancestor != null && ancestor.getType() != ItemType.OBJECT) {
                throw new IllegalArgumentException(
                        "Cannot write field '"
                                + absPath
                                + "': '"
                                + path
                                + "' exists but is not an object.");
            }
        }
        return parts;
    }

    private void fillParents(String[] parts) throws Exception {
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) path.append(SEPARATOR);
            path.append(parts[i]);

            String cur = path.toString();
            String parent = (i == 0) ? ROOT_KEY : path.substring(0, path.lastIndexOf(SEPARATOR));

            if (!store.contains(cur)) {
                store.put(cur, new MemoryItem()); // OBJECT node
            }
            if (!store.contains(parent)) {
                store.put(parent, new MemoryItem()); // make sure parent exists
            }
            // update parent.subKeys
            MemoryItem parentNode = store.get(parent);
            parentNode.getSubKeys().add(parts[i]);
            store.put(parent, parentNode);
        }
    }

    /** Represents an item (nested object or primitive value) stored in the short-term memory. */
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
