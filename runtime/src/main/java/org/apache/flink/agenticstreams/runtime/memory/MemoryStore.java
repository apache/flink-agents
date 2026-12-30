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

/**
 * Stores Memory nodes by absolute path. An object node indexes its immediate children, while a
 * value node holds a leaf. The empty path identifies the root index.
 *
 * <p>Root Actions have private views over keyed state. Actions within a subgraph invocation share
 * its call-local store. The store owns the nodes and determines when a write needs a copy.
 */
public interface MemoryStore {
    /**
     * Looks up a node without creating it. The returned node may belong to shared keyed state.
     *
     * @param key absolute path to look up
     * @return the visible node, or null if the path is absent
     */
    MemoryItem get(String key) throws Exception;

    /**
     * Obtains a locally writable index after the entire write path has passed validation.
     * Call-local stores already own their nodes. Stores that read shared nodes must detach the
     * index before its first modification.
     *
     * @param key absolute path of the parent
     * @param parent the object returned by {@link #get} for this path
     * @return the parent to update and put back into this view
     */
    default MemoryItem writableParent(String key, MemoryItem parent) {
        return parent;
    }

    /**
     * Makes a node visible to subsequent reads in this view.
     *
     * @param key absolute path of the node
     * @param value the object or value node to store
     */
    void put(String key, MemoryItem value) throws Exception;

    /**
     * Checks whether a node exists, including a leaf whose value is null.
     *
     * @param key absolute path to check
     * @return true if the node is visible in this view
     */
    boolean contains(String key) throws Exception;
}
