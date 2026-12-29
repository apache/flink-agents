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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link MemoryObject}. */
public class MemoryObjectTest {

    private MemoryObject memory;
    private List<MemoryUpdate> memoryUpdates;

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

    @BeforeEach
    void setUp() throws Exception {
        ForTestMemoryMapState<MemoryObjectImpl.MemoryItem> mapState = new ForTestMemoryMapState<>();
        memoryUpdates = new LinkedList<>();
        memory =
                new MemoryObjectImpl(
                        MemoryObject.MemoryType.SHORT_TERM,
                        new CachedMemoryStore(mapState),
                        MemoryObjectImpl.ROOT_KEY,
                        memoryUpdates);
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
    public void testNewObject() throws Exception {
        MemoryObject obj = memory.newObject("level1", false);
        assertNotNull(obj);
        assertTrue(obj.isNestedObject());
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
                .containsExactly(new MemoryUpdate("a", 1), new MemoryUpdate("o", null, true));
    }

    @Test
    void testIsExist() throws Exception {
        memory.set("exist", 1);
        assertTrue(memory.isExist("exist"));
        assertFalse(memory.isExist("not.exist"));
    }

    @Test
    void testMemoryUpdates() throws Exception {
        memory.set("str", "hello");
        memory = memory.newObject("str", true);
        memory.set("test", 100);
        memory = memory.newObject("new_str", false);
        memory.set("int", 42);
        memory.set("str", "world");

        assertThat(memoryUpdates)
                .containsExactlyInAnyOrder(
                        new MemoryUpdate("str", "hello"),
                        new MemoryUpdate("str", null, true),
                        new MemoryUpdate("str.test", 100),
                        new MemoryUpdate("str.new_str", null, true),
                        new MemoryUpdate("str.new_str.int", 42),
                        new MemoryUpdate("str.new_str.str", "world"));
    }
}
