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
package org.apache.flink.agenticstreams.runtime.actionstate;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;

import java.io.IOException;

/** Shared typed-key serializer and key-generation helper for action-state tests. */
final class ActionStateTestUtils {

    static final TypeSerializer<Object> KEY_SERIALIZER = createKeySerializer();

    private ActionStateTestUtils() {}

    static TypeSerializer<Object> createKeySerializer() {
        return TypeInformation.of(Object.class).createSerializer(new SerializerConfigImpl());
    }

    static ActionStateKeyEncoder createKeyEncoder(int maxParallelism) {
        return new ActionStateKeyEncoder(maxParallelism, KEY_SERIALIZER);
    }

    /** Encodes a record value as the store's producer writes it; {@code null} stays a tombstone. */
    static byte[] valueBytes(ActionState state) {
        return state == null ? null : ActionStateSerde.serialize(state);
    }

    static String generateKey(
            Object key, long seqNum, Action action, Event event, int maxParallelism)
            throws IOException {
        return createKeyEncoder(maxParallelism).generateKey(key, seqNum, action, event);
    }
}
