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
package org.apache.flink.agents.runtime.utils;

import org.apache.flink.api.common.typeutils.SimpleTypeSerializerSnapshot;
import org.apache.flink.api.common.typeutils.TypeSerializerSnapshot;
import org.apache.flink.api.common.typeutils.base.TypeSerializerSingleton;
import org.apache.flink.api.common.typeutils.base.array.BytePrimitiveArraySerializer;
import org.apache.flink.core.memory.DataInputView;
import org.apache.flink.core.memory.DataOutputView;
import org.apache.flink.util.InstantiationUtil;

import java.io.IOException;
import java.io.NotSerializableException;
import java.io.Serializable;

/** Length-prefixed Java serialization for opted-in, serializable application object graphs. */
public final class SerializableStateSerializer<T extends Serializable>
        extends TypeSerializerSingleton<T> {

    @Override
    public boolean isImmutableType() {
        return false;
    }

    @Override
    public T createInstance() {
        return null;
    }

    @Override
    public T copy(T value) {
        try {
            return decode(encode(value));
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot copy agent state value", e);
        }
    }

    @Override
    public T copy(T value, T reuse) {
        return copy(value);
    }

    @Override
    public int getLength() {
        return -1;
    }

    @Override
    public void serialize(T value, DataOutputView output) throws IOException {
        BytePrimitiveArraySerializer.INSTANCE.serialize(encode(value), output);
    }

    @Override
    public T deserialize(DataInputView input) throws IOException {
        return decode(BytePrimitiveArraySerializer.INSTANCE.deserialize(input));
    }

    @Override
    public T deserialize(T reuse, DataInputView input) throws IOException {
        return deserialize(input);
    }

    @Override
    public void copy(DataInputView input, DataOutputView output) throws IOException {
        BytePrimitiveArraySerializer.INSTANCE.copy(input, output);
    }

    @Override
    public TypeSerializerSnapshot<T> snapshotConfiguration() {
        return new Snapshot<>();
    }

    private static byte[] encode(Serializable value) throws IOException {
        try {
            return InstantiationUtil.serializeObject(value);
        } catch (NotSerializableException e) {
            throw new IOException(
                    "Agent state requires Serializable values when pipeline.generic-types=false: "
                            + e.getMessage(),
                    e);
        }
    }

    private static <T> T decode(byte[] bytes) throws IOException {
        try {
            return InstantiationUtil.deserializeObject(
                    bytes, Thread.currentThread().getContextClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IOException("Cannot load the class of a checkpointed agent value", e);
        }
    }

    public static final class Snapshot<T extends Serializable>
            extends SimpleTypeSerializerSnapshot<T> {
        public Snapshot() {
            super(SerializableStateSerializer::new);
        }
    }
}
