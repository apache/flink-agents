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

import java.util.HashMap;
import java.util.Map;

/**
 * Ephemeral memory store backing one sub-agent call's isolated memory view. An internal sub-agent
 * does not share memory with its caller: reads and writes stay within this store, so the caller's
 * persisted memory is never visible to the child and the child's writes never reach the caller's
 * keyed state.
 */
public class IsolatedCachedMemoryStore implements MemoryStore {
    private final Map<String, MemoryItem> ownCache = new HashMap<>();

    @Override
    public MemoryItem get(String key) throws Exception {
        // No read-through: an internal sub-agent sees only what its own call has written.
        return ownCache.get(key);
    }

    @Override
    public void put(String key, MemoryItem value) throws Exception {
        ownCache.put(key, value);
    }

    @Override
    public void linkChild(String key, MemoryItem existing, String childName) {
        ownCache.computeIfAbsent(key, ignored -> new MemoryItem()).getSubKeys().add(childName);
    }

    @Override
    public boolean contains(String key) throws Exception {
        return ownCache.containsKey(key);
    }
}
