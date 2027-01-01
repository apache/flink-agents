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
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;

/**
 * Memory shared by the Actions in one chat invocation. When a path has no local entry, {@link #get}
 * copies the node from the caller's view if it exists. Each path is copied independently. {@link
 * #contains} checks for a node without copying it.
 *
 * <p>Writes and changes to copied values or child indexes stay local to the call.
 */
public final class ReadThroughMemoryStore extends IsolatedCachedMemoryStore {
    private final MemoryStore parent;
    private final TypeSerializer<MemoryItem> serializer =
            TypeInformation.of(MemoryItem.class).createSerializer(new SerializerConfigImpl());

    public ReadThroughMemoryStore(MemoryStore parent) {
        this.parent = parent;
    }

    @Override
    public MemoryItem get(String key) throws Exception {
        MemoryItem local = super.get(key);
        if (local != null) {
            return local;
        }
        MemoryItem item = parent.getWithChildIndex(key);
        if (item == null) {
            return null;
        }
        // Copy before exposing anything: copying on put is too late for a List/Map or
        // MemoryItem.subKeys mutated through a reference returned by get.
        MemoryItem copy = serializer.copy(item);
        super.put(key, copy);
        return copy;
    }

    @Override
    public boolean contains(String key) throws Exception {
        return super.contains(key) || parent.contains(key);
    }
}
