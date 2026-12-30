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

/**
 * Sensory and Short-Term Memory shared by the Actions in one subgraph invocation.
 *
 * <p>The scope owns both stores for the lifetime of the call. Each Action keeps its own journal of
 * writes and observations, including when a completed Action is replayed within the call.
 */
public final class MemoryScope {
    private final MemoryStore sensoryMemStore;
    private final MemoryStore shortTermMemStore;

    public MemoryScope(MemoryStore sensoryMemStore, MemoryStore shortTermMemStore) {
        this.sensoryMemStore = sensoryMemStore;
        this.shortTermMemStore = shortTermMemStore;
    }

    /** An internal sub-agent starts with empty stores that remain private to its invocation. */
    public static MemoryScope isolated() {
        return new MemoryScope(new IsolatedCachedMemoryStore(), new IsolatedCachedMemoryStore());
    }

    /** A chat call reads copies of its caller's nodes and keeps its own writes local. */
    public static MemoryScope readThrough(
            MemoryStore sensoryMemStore, MemoryStore shortTermMemStore) {
        return new MemoryScope(
                new ReadThroughMemoryStore(sensoryMemStore),
                new ReadThroughMemoryStore(shortTermMemStore));
    }

    public MemoryStore getSensoryMemStore() {
        return sensoryMemStore;
    }

    public MemoryStore getShortTermMemStore() {
        return shortTermMemStore;
    }
}
