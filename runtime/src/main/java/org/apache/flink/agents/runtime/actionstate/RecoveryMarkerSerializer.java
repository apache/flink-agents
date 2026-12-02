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
package org.apache.flink.agents.runtime.actionstate;

import org.apache.flink.api.common.typeutils.SimpleTypeSerializerSnapshot;
import org.apache.flink.api.common.typeutils.TypeSerializerSchemaCompatibility;
import org.apache.flink.api.common.typeutils.TypeSerializerSnapshot;
import org.apache.flink.api.common.typeutils.base.IntSerializer;
import org.apache.flink.api.common.typeutils.base.LongSerializer;
import org.apache.flink.api.common.typeutils.base.MapSerializer;
import org.apache.flink.api.common.typeutils.base.StringSerializer;
import org.apache.flink.api.common.typeutils.base.TypeSerializerSingleton;
import org.apache.flink.api.java.typeutils.runtime.kryo.KryoSerializerSnapshot;
import org.apache.flink.core.memory.DataInputView;
import org.apache.flink.core.memory.DataOutputView;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Serializer for the recovery markers produced by the durable stores. */
final class RecoveryMarkerSerializer extends TypeSerializerSingleton<Object> {

    static final RecoveryMarkerSerializer INSTANCE = new RecoveryMarkerSerializer();

    private static final int FLUSS_OFFSETS = 0;
    private static final int KAFKA_MARKER = 1;
    private static final MapSerializer<Integer, Long> OFFSETS_SERIALIZER =
            new MapSerializer<>(IntSerializer.INSTANCE, LongSerializer.INSTANCE);

    private RecoveryMarkerSerializer() {}

    @Override
    public boolean isImmutableType() {
        return false;
    }

    @Override
    public Object createInstance() {
        return Map.of();
    }

    @Override
    public Object copy(Object value) {
        // Kafka markers own an immutable copy of their offsets.
        return value instanceof Map ? new HashMap<>((Map<?, ?>) value) : value;
    }

    @Override
    public Object copy(Object value, Object reuse) {
        return copy(value);
    }

    @Override
    public int getLength() {
        return -1;
    }

    @Override
    public void serialize(Object value, DataOutputView target) throws IOException {
        if (value instanceof KafkaActionStateRecoveryMarker) {
            KafkaActionStateRecoveryMarker marker = (KafkaActionStateRecoveryMarker) value;
            target.writeByte(KAFKA_MARKER);
            target.writeInt(marker.getSchemaVersion());
            StringSerializer.INSTANCE.serialize(marker.getTopic(), target);
            StringSerializer.INSTANCE.serialize(marker.getTopicId(), target);
            OFFSETS_SERIALIZER.serialize(marker.getOffsets(), target);
        } else if (value instanceof Map) {
            Map<?, ?> offsets = (Map<?, ?>) value;
            for (Map.Entry<?, ?> entry : offsets.entrySet()) {
                if (!(entry.getKey() instanceof Integer)
                        || !(entry.getValue() instanceof Long)
                        || (Integer) entry.getKey() < 0
                        || (Long) entry.getValue() < 0) {
                    throw new IOException("Invalid recovery marker offset: " + entry);
                }
            }
            @SuppressWarnings("unchecked")
            Map<Integer, Long> typedOffsets = (Map<Integer, Long>) offsets;
            target.writeByte(FLUSS_OFFSETS);
            OFFSETS_SERIALIZER.serialize(typedOffsets, target);
        } else {
            throw new IOException("Unsupported durable recovery marker: " + value);
        }
    }

    @Override
    public Object deserialize(DataInputView source) throws IOException {
        int kind = source.readUnsignedByte();
        switch (kind) {
            case FLUSS_OFFSETS:
                return OFFSETS_SERIALIZER.deserialize(source);
            case KAFKA_MARKER:
                return new KafkaActionStateRecoveryMarker(
                        source.readInt(),
                        StringSerializer.INSTANCE.deserialize(source),
                        StringSerializer.INSTANCE.deserialize(source),
                        OFFSETS_SERIALIZER.deserialize(source));
            default:
                throw new IOException("Unknown durable recovery marker kind: " + kind);
        }
    }

    @Override
    public Object deserialize(Object reuse, DataInputView source) throws IOException {
        return deserialize(source);
    }

    @Override
    public void copy(DataInputView source, DataOutputView target) throws IOException {
        serialize(deserialize(source), target);
    }

    @Override
    public TypeSerializerSnapshot<Object> snapshotConfiguration() {
        return new Snapshot();
    }

    public static final class Snapshot extends SimpleTypeSerializerSnapshot<Object> {
        public Snapshot() {
            super(() -> INSTANCE);
        }

        @Override
        public TypeSerializerSchemaCompatibility<Object> resolveSchemaCompatibility(
                TypeSerializerSnapshot<Object> oldSnapshot) {
            // Operator state reads old entries with their saved serializer before registering
            // this descriptor. The next checkpoint writes those objects with this serializer.
            if (oldSnapshot instanceof KryoSerializerSnapshot) {
                return TypeSerializerSchemaCompatibility.compatibleAfterMigration();
            }
            return super.resolveSchemaCompatibility(oldSnapshot);
        }
    }
}
