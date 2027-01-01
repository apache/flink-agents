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
import org.apache.flink.agenticstreams.api.context.MemoryUpdate;
import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl.MemoryItem;
import org.apache.flink.api.common.state.StateTtlConfig;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class CachedMemoryStoreTest {
    private static final StateTtlConfig READ_TTL =
            StateTtlConfig.newBuilder(Duration.ofMillis(100))
                    .setUpdateType(StateTtlConfig.UpdateType.OnReadAndWrite)
                    .build();

    @Test
    void readsLocalWritesAndFallsThroughToCommittedNodes() throws Exception {
        var state = new ForTestMemoryMapState<MemoryItem>();
        var original = new MemoryItem(1);
        var other = new MemoryItem(2);
        state.put("x", original);
        state.put("y", other);
        var view = new CachedMemoryStore(state);
        var local = new MemoryItem(3);
        view.put("x", local);
        view.put("z", new MemoryItem());

        assertThat(view.get("x")).isSameAs(local);
        assertThat(state.get("x")).isSameAs(original);
        assertThat(view.get("y")).isSameAs(other);
        assertThat(view.contains("y")).isTrue();
        assertThat(view.contains("z")).isTrue();
        assertThat(state.contains("z")).isFalse();
        assertThat(view.contains("missing")).isFalse();
    }

    @Test
    void pendingWritesRemainPrivateUntilCommit() throws Exception {
        var state = new ForTestMemoryMapState<MemoryItem>();
        var memory = new KeyedMemory(state);
        memory.prepare(List.of(new MemoryUpdate("user.name", "Alice"))).run();
        var commit = memory.prepare(List.of(new MemoryUpdate("user.city", "Paris")));

        assertThat(state.get("user").getSubKeys()).containsExactly("name");
        assertThat(state.contains("user.city")).isFalse();

        commit.run();
        assertThat(state.get("user").getSubKeys()).containsExactlyInAnyOrder("name", "city");
        assertThat(state.get("user.city").getValue()).isEqualTo("Paris");
    }

    @Test
    void localTypeChecksDoNotReadTheCommittedIndex() throws Exception {
        CountingState state = new CountingState();
        new KeyedMemory(state).prepare(List.of(new MemoryUpdate("user.seed", 1))).run();
        var memory =
                new MemoryObjectImpl(
                        MemoryObject.MemoryType.SHORT_TERM,
                        new CachedMemoryStore(state),
                        MemoryObjectImpl.ROOT_KEY,
                        new ArrayList<>());
        memory.set("user.left", 2);
        var user = memory.get("user");

        int before = state.reads;
        assertThat(user.isNestedObject()).isTrue();
        assertThat(user.getValue()).isNull();
        assertThat(state.reads).isEqualTo(before);
        assertThat(user.getFieldNames()).containsExactlyInAnyOrder("seed", "left");
    }

    @Test
    void fieldEnumerationKeepsTheRootAliveAcrossTtlIntervals() throws Exception {
        AtomicLong time = new AtomicLong();
        var state =
                new ForTestMemoryMapState<MemoryItem>() {
                    private long rootAccess;

                    @Override
                    public MemoryItem get(String key) {
                        if (key.isEmpty()) {
                            if (time.get() - rootAccess >= 100) {
                                remove(key);
                            }
                            rootAccess = time.get();
                        }
                        return super.get(key);
                    }
                };
        var memory = new KeyedMemory(state, READ_TTL, time::get);
        memory.prepare(
                        List.of(
                                new MemoryUpdate("a", 1),
                                new MemoryUpdate("b", 2),
                                new MemoryUpdate("c", 3)))
                .run();

        // The consumer takes longer than a TTL interval to visit all three fields.
        memory.newView().forEachField("", (name, item) -> time.addAndGet(60));
        assertThat(state.get("")).isNotNull();
    }

    private static final class CountingState extends ForTestMemoryMapState<MemoryItem> {
        int reads;

        @Override
        public MemoryItem get(String key) {
            reads++;
            return super.get(key);
        }

        @Override
        public boolean contains(String key) {
            reads++;
            return super.contains(key);
        }
    }

    @Test
    void readingEmptyMemoryDoesNotCreateTheRoot() throws Exception {
        var state = new ForTestMemoryMapState<MemoryItem>();
        var store = new CachedMemoryStore(state);
        var memory =
                new MemoryObjectImpl(
                        MemoryObject.MemoryType.SHORT_TERM,
                        store,
                        MemoryObjectImpl.ROOT_KEY,
                        new ArrayList<>());
        assertThat(memory.isNestedObject()).isTrue();
        assertThat(memory.getFields()).isEmpty();
        assertThat(memory.get("missing")).isNull();
        assertThat(store.contains(MemoryObjectImpl.ROOT_KEY)).isFalse();
    }
}
