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
package org.apache.flink.agents.runtime.timer;

import org.apache.flink.agents.api.context.TimerMode;
import org.apache.flink.annotation.Internal;
import org.apache.flink.api.common.typeutils.SimpleTypeSerializerSnapshot;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.api.common.typeutils.TypeSerializerSchemaCompatibility;
import org.apache.flink.api.common.typeutils.TypeSerializerSnapshot;
import org.apache.flink.api.common.typeutils.base.LongSerializer;
import org.apache.flink.api.common.typeutils.base.StringSerializer;
import org.apache.flink.api.common.typeutils.base.TypeSerializerSingleton;
import org.apache.flink.api.common.typeutils.base.array.BytePrimitiveArraySerializer;
import org.apache.flink.api.java.typeutils.runtime.NullableSerializer;
import org.apache.flink.api.java.typeutils.runtime.kryo.KryoSerializerSnapshot;
import org.apache.flink.core.memory.DataInputView;
import org.apache.flink.core.memory.DataOutputView;
import org.apache.flink.streaming.api.TimeDomain;

import java.io.IOException;

/** Serializer for the keyed timer registration, including its already encoded payloads. */
@Internal
public final class TimerOperationSerializer extends TypeSerializerSingleton<TimerOperation> {
    public static final TimerOperationSerializer INSTANCE = new TimerOperationSerializer();

    private static final TypeSerializer<byte[]> BYTES =
            NullableSerializer.wrap(BytePrimitiveArraySerializer.INSTANCE, false);
    private static final TypeSerializer<Long> TIMESTAMP =
            NullableSerializer.wrap(LongSerializer.INSTANCE, false);

    private TimerOperationSerializer() {}

    @Override
    public boolean isImmutableType() {
        return false;
    }

    @Override
    public TimerOperation createInstance() {
        return new TimerOperation();
    }

    @Override
    public TimerOperation copy(TimerOperation value) {
        return new TimerOperation(
                value.getTimerId(),
                value.getTime(),
                value.isRelative(),
                BYTES.copy(value.getEventBytes()),
                value.getMode(),
                value.getTimeDomain(),
                BYTES.copy(value.getOwnerContextBytes()),
                value.getSourceTimestamp(),
                value.getOccurrenceId());
    }

    @Override
    public TimerOperation copy(TimerOperation value, TimerOperation reuse) {
        return copy(value);
    }

    @Override
    public int getLength() {
        return -1;
    }

    @Override
    public void serialize(TimerOperation value, DataOutputView target) throws IOException {
        StringSerializer.INSTANCE.serialize(value.getTimerId(), target);
        target.writeLong(value.getTime());
        target.writeBoolean(value.isRelative());
        BYTES.serialize(value.getEventBytes(), target);
        writeEnum(value.getMode(), target);
        writeEnum(value.getTimeDomain(), target);
        BYTES.serialize(value.getOwnerContextBytes(), target);
        TIMESTAMP.serialize(value.getSourceTimestamp(), target);
        StringSerializer.INSTANCE.serialize(value.getOccurrenceId(), target);
    }

    @Override
    public TimerOperation deserialize(DataInputView source) throws IOException {
        return new TimerOperation(
                StringSerializer.INSTANCE.deserialize(source),
                source.readLong(),
                source.readBoolean(),
                BYTES.deserialize(source),
                readEnum(TimerMode.class, source),
                readEnum(TimeDomain.class, source),
                BYTES.deserialize(source),
                TIMESTAMP.deserialize(source),
                StringSerializer.INSTANCE.deserialize(source));
    }

    @Override
    public TimerOperation deserialize(TimerOperation reuse, DataInputView source)
            throws IOException {
        return deserialize(source);
    }

    @Override
    public void copy(DataInputView source, DataOutputView target) throws IOException {
        StringSerializer.INSTANCE.copy(source, target);
        target.writeLong(source.readLong());
        target.writeBoolean(source.readBoolean());
        BYTES.copy(source, target);
        StringSerializer.INSTANCE.copy(source, target);
        StringSerializer.INSTANCE.copy(source, target);
        BYTES.copy(source, target);
        TIMESTAMP.copy(source, target);
        StringSerializer.INSTANCE.copy(source, target);
    }

    private static void writeEnum(Enum<?> value, DataOutputView target) throws IOException {
        StringSerializer.INSTANCE.serialize(value == null ? null : value.name(), target);
    }

    private static <E extends Enum<E>> E readEnum(Class<E> type, DataInputView source)
            throws IOException {
        String name = StringSerializer.INSTANCE.deserialize(source);
        if (name == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, name);
        } catch (IllegalArgumentException e) {
            throw new IOException(
                    "Unknown " + type.getSimpleName() + " in timer state: " + name, e);
        }
    }

    @Override
    public TypeSerializerSnapshot<TimerOperation> snapshotConfiguration() {
        return new Snapshot();
    }

    public static final class Snapshot extends SimpleTypeSerializerSnapshot<TimerOperation> {
        public Snapshot() {
            super(() -> INSTANCE);
        }

        @Override
        public TypeSerializerSchemaCompatibility<TimerOperation> resolveSchemaCompatibility(
                TypeSerializerSnapshot<TimerOperation> oldSnapshot) {
            // The previous timer map descriptor inferred a Kryo serializer for TimerOperation.
            if (oldSnapshot instanceof KryoSerializerSnapshot) {
                return TypeSerializerSchemaCompatibility.compatibleAfterMigration();
            }
            return super.resolveSchemaCompatibility(oldSnapshot);
        }
    }
}
