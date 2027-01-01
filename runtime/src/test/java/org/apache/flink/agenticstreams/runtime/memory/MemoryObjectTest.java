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
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link MemoryObject}. */
public class MemoryObjectTest {

    private final ForTestMemoryMapState<MemoryObjectImpl.MemoryItem> mapState =
            new ForTestMemoryMapState<>();
    private final KeyedMemory keyedMemory = new KeyedMemory(mapState);
    private final List<MemoryUpdate> memoryUpdates = new ArrayList<>();
    private final MemoryObject memory = view(memoryUpdates);

    private MemoryObject view(List<MemoryUpdate> updates) {
        return new MemoryObjectImpl(
                MemoryObject.MemoryType.SHORT_TERM,
                keyedMemory.newView(),
                MemoryObjectImpl.ROOT_KEY,
                updates);
    }

    /** Returns a fresh view so assertions read the committed state. */
    private MemoryObject commit() throws Exception {
        keyedMemory.prepare(memoryUpdates).run();
        return view(new ArrayList<>());
    }

    /** Simple POJO example. */
    static class Person {
        String name;
        int age;

        Person(String n, int a) {
            this.name = n;
            this.age = a;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Person)) return false;
            Person p = (Person) o;
            return age == p.age && Objects.equals(name, p.name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, age);
        }
    }

    @Test
    public void testSetAndGet() throws Exception {
        memory.set("str", "hello");
        assertEquals("hello", memory.get("str").getValue());

        memory.set("int", 42);
        assertEquals(42, memory.get("int").getValue());

        memory.set("float", 3.14f);
        assertEquals(3.14f, memory.get("float").getValue());

        memory.set("double", 1.618);
        assertEquals(1.618, memory.get("double").getValue());

        memory.set("bool", true);
        assertEquals(true, memory.get("bool").getValue());

        byte[] bytes = {1, 2, 3};
        memory.set("bytes", bytes);
        assertArrayEquals(bytes, (byte[]) memory.get("bytes").getValue());

        // List
        List<String> list = Arrays.asList("x", "y", "z");
        memory.set("list", list);
        assertEquals(list, memory.get("list").getValue());

        // Map (dict)
        Map<String, Integer> dict = new HashMap<>();
        dict.put("k1", 1);
        dict.put("k2", 2);
        memory.set("dict", dict);
        assertEquals(dict, memory.get("dict").getValue());

        // Custom POJO
        Person alice = new Person("Alice", 23);
        memory.set("pojo", alice);
        assertEquals(alice, memory.get("pojo").getValue());
    }

    @Test
    void emptyObjectAndNullLeafRemainDistinct() throws Exception {
        assertTrue(memory.newObject("empty").isNestedObject());
        memory.set("maybe", null);

        MemoryObject committed = commit();
        assertTrue(committed.get("empty").isNestedObject());
        assertTrue(committed.get("empty").getFieldNames().isEmpty());
        assertFalse(committed.get("maybe").isNestedObject());
        assertNull(committed.get("maybe").getValue());
        committed.set("empty.child", 1);
        assertThrows(IllegalArgumentException.class, () -> committed.set("maybe.child", 1));
    }

    @Test
    void localWritesAndCommittedSiblingsShareOneView() throws Exception {
        keyedMemory.prepare(List.of(new MemoryUpdate("user.seed", 0))).run();
        memory.set("user.left", 1);
        keyedMemory.prepare(List.of(new MemoryUpdate("user.right", 2))).run();

        assertEquals(2, memory.get("user.right").getValue());
        assertThat(memory.get("user").getFieldNames())
                .containsExactlyInAnyOrder("seed", "left", "right");
        assertThat(memory.get("user").getFields())
                .containsExactlyInAnyOrderEntriesOf(Map.of("seed", 0, "left", 1, "right", 2));
        assertFalse(mapState.contains("user.left"));
    }

    @Test
    void localValueHidesConcurrentlyCommittedDescendantsUntilValidation() throws Exception {
        memory.set("user", 42);
        keyedMemory.prepare(List.of(new MemoryUpdate("user.address.city", "Paris"))).run();

        assertEquals(42, memory.get("user").getValue());
        assertFalse(memory.isExist("user.address"));
        assertNull(memory.get("user.address.city"));
        assertThrows(IllegalArgumentException.class, this::commit);
        assertEquals("Paris", view(new ArrayList<>()).get("user.address.city").getValue());
    }

    @Test
    void creatingAnObjectPreservesChildrenFromAnotherCommit() throws Exception {
        memory.newObject("user", true).set("name", "alice");
        // The other Action commits a child while this Action still has its own view of user.
        keyedMemory.prepare(List.of(new MemoryUpdate("user.city", "Paris"))).run();

        MemoryObject user = commit().get("user");
        assertThat(user.getFieldNames()).containsExactlyInAnyOrder("name", "city");
        assertThat(user.getFields())
                .containsExactlyInAnyOrderEntriesOf(Map.of("name", "alice", "city", "Paris"));
    }

    @Test
    void testDeepNestedObjects() throws Exception {
        Map<String, Object> meta = new HashMap<>();
        meta.put("id", 123);
        meta.put("tags", Arrays.asList("flink", "ai"));

        memory.set("a.b.c.d.e", meta);
        assertEquals(meta, memory.get("a.b.c.d.e").getValue());

        MemoryObject levelA = memory.get("a");
        assertTrue(levelA.getFieldNames().contains("b"));
        MemoryObject levelB = levelA.get("b");
        assertTrue(levelB.getFieldNames().contains("c"));
    }

    @Test
    void testFieldNamesAndFields() throws Exception {
        memory.set("x", 1);
        memory.set("y", 2);
        memory.newObject("obj", false).set("inner", 3);

        List<String> names = memory.getFieldNames();
        assertTrue(names.containsAll(Arrays.asList("x", "y", "obj")));

        Map<String, Object> fields = memory.getFields();
        assertEquals(1, fields.get("x"));
        assertEquals(2, fields.get("y"));
        assertEquals("NestedObject", fields.get("obj"));
    }

    @Test
    void testOverwriteRules() throws Exception {
        memory.newObject("conflict", false);
        assertThrows(IllegalArgumentException.class, () -> memory.set("conflict", 100));

        memory.set("scalar", 5);
        assertThrows(IllegalArgumentException.class, () -> memory.newObject("scalar", false));

        MemoryObject obj = memory.newObject("scalar", true);
        obj.set("k", "v");
        assertEquals("v", memory.get("scalar.k").getValue());
        assertEquals("v", commit().get("scalar.k").getValue());
    }

    @Test
    void testSetUnderValueAncestorIsRejectedWithoutSideEffects() throws Exception {
        memory.set("a", 1);

        assertThatThrownBy(() -> memory.set("a.b", 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot write field 'a.b': 'a' exists but is not an object.");
        assertThatThrownBy(() -> memory.set("a.b.c", 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot write field 'a.b.c': 'a' exists but is not an object.");
        MemoryObject valueHandle = memory.get("a");
        assertThatThrownBy(() -> valueHandle.set("b", 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot write field 'a.b': 'a' exists but is not an object.");

        // The rejected writes must not leave intermediate nodes or recorded updates behind.
        assertFalse(memory.isExist("a.b"));
        assertFalse(memory.isExist("a.b.c"));
        assertEquals(1, memory.get("a").getValue());
        assertThat(memory.getFields()).containsOnly(Map.entry("a", 1));
        assertThat(memoryUpdates).containsExactly(new MemoryUpdate("a", 1));
    }

    @Test
    void testNewObjectUnderValueAncestorIsRejectedWithoutSideEffects() throws Exception {
        memory.set("a", 1);

        assertThatThrownBy(() -> memory.newObject("a.b"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot write field 'a.b': 'a' exists but is not an object.");
        // overwrite applies to the target field, not to its ancestors.
        assertThatThrownBy(() -> memory.newObject("a.b", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot write field 'a.b': 'a' exists but is not an object.");
        assertThatThrownBy(() -> memory.newObject("a.b.c"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot write field 'a.b.c': 'a' exists but is not an object.");

        assertFalse(memory.isExist("a.b"));
        assertEquals(1, memory.get("a").getValue());
        assertThat(memoryUpdates).containsExactly(new MemoryUpdate("a", 1));
    }

    @Test
    void testSetWithEmptyPathComponentIsRejectedWithoutSideEffects() throws Exception {
        memory.set("a", 1);
        memory.newObject("o");

        for (String path : new String[] {"a.", ".a", "a..b", "", "o.", "o..b"}) {
            assertThatThrownBy(() -> memory.set(path, 2))
                    .as("set(\"%s\")", path)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Cannot write field '" + path + "': path has an empty component.");
        }
        MemoryObject nested = memory.get("o");
        assertThatThrownBy(() -> nested.set("", 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot write field 'o.': path has an empty component.");

        assertMemoryHoldsOnlyValueAAndEmptyObjectO();
    }

    @Test
    void testNewObjectWithEmptyPathComponentIsRejectedWithoutSideEffects() throws Exception {
        memory.set("a", 1);
        memory.newObject("o");

        for (String path : new String[] {"a.", ".a", "a..b", "", "o.", "o..b"}) {
            for (boolean overwrite : new boolean[] {false, true}) {
                assertThatThrownBy(() -> memory.newObject(path, overwrite))
                        .as("newObject(\"%s\", %s)", path, overwrite)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(
                                "Cannot write field '" + path + "': path has an empty component.");
            }
        }
        MemoryObject nested = memory.get("o");
        assertThatThrownBy(() -> nested.newObject("", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cannot write field 'o.': path has an empty component.");

        assertMemoryHoldsOnlyValueAAndEmptyObjectO();
    }

    private void assertMemoryHoldsOnlyValueAAndEmptyObjectO() throws Exception {
        for (String path : new String[] {"a.", ".a", "a..b", "o.", "o..b"}) {
            assertFalse(memory.isExist(path), path);
        }
        assertEquals(1, memory.get("a").getValue());
        assertThat(memory.get("o").getFields()).isEmpty();
        assertThat(memory.getFields())
                .containsOnly(Map.entry("a", 1), Map.entry("o", "NestedObject"));
        assertThat(memoryUpdates)
                .containsExactly(new MemoryUpdate("a", 1), MemoryUpdate.newObject("o", false));
    }

    @Test
    void testIsExist() throws Exception {
        memory.set("exist", 1);
        assertTrue(memory.isExist("exist"));
        assertFalse(memory.isExist("not.exist"));
    }

    @Test
    void recordsAbsolutePathsInWriteOrder() throws Exception {
        memory.set("str", "hello");
        MemoryObject parent = memory.newObject("str", true);
        parent.set("test", 100);
        MemoryObject child = parent.newObject("new_str");
        child.set("int", 42);
        child.set("str", "world");

        assertThat(memoryUpdates)
                .containsExactly(
                        new MemoryUpdate("str", "hello"),
                        MemoryUpdate.newObject("str", true),
                        new MemoryUpdate("str.test", 100),
                        MemoryUpdate.newObject("str.new_str", false),
                        new MemoryUpdate("str.new_str.int", 42),
                        new MemoryUpdate("str.new_str.str", "world"));
        assertThat(commit().get("str.new_str").getFields())
                .containsExactlyInAnyOrderEntriesOf(Map.of("int", 42, "str", "world"));
    }
}
