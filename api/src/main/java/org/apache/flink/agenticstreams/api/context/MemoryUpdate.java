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
package org.apache.flink.agenticstreams.api.context;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import org.apache.flink.agenticstreams.api.annotation.Internal;

import java.io.Serializable;
import java.util.Objects;

/**
 * A write to Sensory or Short-Term Memory, identified by its absolute path.
 *
 * <p>An Action records its successful writes in order. For keyed Memory, the runtime applies these
 * writes to the latest state at commit. Actions in a private subgraph scope write directly to the
 * call's stores. The Action State Store, when configured, saves the ordered writes with the
 * completed Action for recovery.
 */
@JsonSerialize()
@JsonDeserialize()
@Internal
public final class MemoryUpdate implements Serializable {
    private static final long serialVersionUID = 1L;

    /** The operation determines how to interpret a null payload and an existing target. */
    public enum Operation {
        /** Write a leaf, including an explicit null. An object at the target is a conflict. */
        SET_VALUE,

        /** Create an object or reuse an existing one. A value at the target is a conflict. */
        NEW_OBJECT,

        /** Also allow replacing a value at the target. Existing objects keep their children. */
        NEW_OBJECT_OVERWRITE
    }

    private final String path;
    private final Object value;
    private final Operation operation;

    /**
     * Creates a new MemoryUpdate instance describing a value write.
     *
     * @param path the absolute path of the data in Sensory or Short-Term Memory.
     * @param value the new value to set at the specified path.
     */
    public MemoryUpdate(String path, Object value) {
        this(path, value, Operation.SET_VALUE);
    }

    /**
     * Records a call to {@link MemoryObject#newObject(String, boolean)}. Another Action may commit
     * a value at this path between the call and commit, so the overwrite policy matters even when
     * the path is initially absent.
     *
     * @param path absolute path of the object
     * @param overwrite whether the object may replace a value at this path
     * @return the object operation with the caller's overwrite policy
     */
    public static MemoryUpdate newObject(String path, boolean overwrite) {
        return new MemoryUpdate(
                path, null, overwrite ? Operation.NEW_OBJECT_OVERWRITE : Operation.NEW_OBJECT);
    }

    @JsonCreator
    private MemoryUpdate(
            @JsonProperty("path") String path,
            @JsonProperty("value") Object value,
            @JsonProperty("operation") Operation operation) {
        this.path = Objects.requireNonNull(path, "path");
        this.value = value;
        this.operation = Objects.requireNonNull(operation, "operation");
        if (operation != Operation.SET_VALUE && value != null) {
            throw new IllegalArgumentException(
                    "An object-creation update cannot carry a value: " + path);
        }
    }

    /**
     * Gets the path of the memory update.
     *
     * @return the absolute path of the data in Sensory or Short-Term Memory.
     */
    public String getPath() {
        return path;
    }

    /**
     * Returns the leaf payload for {@link Operation#SET_VALUE} and null for object operations. The
     * operation distinguishes an explicit null leaf from an empty object.
     */
    public Object getValue() {
        return value;
    }

    /** Returns the operation to apply at commit and on replay. */
    public Operation getOperation() {
        return operation;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof MemoryUpdate)) return false;
        MemoryUpdate that = (MemoryUpdate) o;
        return path.equals(that.path)
                && Objects.equals(value, that.value)
                && operation == that.operation;
    }

    @Override
    public int hashCode() {
        return Objects.hash(path, value, operation);
    }

    @Override
    public String toString() {
        return "MemoryUpdate{path='"
                + path
                + "', value="
                + value
                + ", operation="
                + operation
                + '}';
    }
}
