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

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import org.apache.flink.agenticstreams.api.Event;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;

import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Tests for {@link KryoRecordSerializer}. The sources target Java 11, so records are compiled. */
@EnabledForJreRange(min = JRE.JAVA_17)
class KryoRecordSerializerTest {

    private static final String SOURCE =
            "import java.util.List;\n"
                    + "public class Records {\n"
                    + "  record Line(String item, java.math.BigDecimal price) {}\n"
                    + "  record Order(int id, double total, String note, List<Line> lines) {\n"
                    + "    Order { if (id < 0) throw new IllegalArgumentException(); }\n"
                    + "  }\n"
                    + "  public static Object order(List<Object> lines) {\n"
                    + "    return new Order(7, 2.5, null, (List) lines);\n"
                    + "  }\n"
                    + "  public static Object line(java.math.BigDecimal price) {\n"
                    + "    return new Line(\"book\", price);\n"
                    + "  }\n"
                    + "}\n";

    @TempDir static Path directory;
    private static ClassLoader loader;
    private static Object order;

    @BeforeAll
    static void compileRecords() throws Exception {
        Path source = Files.writeString(directory.resolve("Records.java"), SOURCE);
        assertEquals(
                0, ToolProvider.getSystemJavaCompiler().run(null, null, null, source.toString()));
        loader =
                new URLClassLoader(
                        new URL[] {directory.toUri().toURL()},
                        KryoRecordSerializerTest.class.getClassLoader());
        Class<?> records = loader.loadClass("Records");
        Object line =
                records.getMethod("line", BigDecimal.class).invoke(null, new BigDecimal("1.10"));
        order =
                records.getMethod("order", java.util.List.class)
                        .invoke(null, new ArrayList<>(Arrays.asList(line, null, line)));
    }

    @Test
    void recordSurvivesKryo() throws Exception {
        Kryo kryo = new Kryo();
        kryo.setRegistrationRequired(false);
        kryo.setReferences(true);
        kryo.setClassLoader(loader);
        kryo.addDefaultSerializer(Class.forName("java.lang.Record"), KryoRecordSerializer.class);
        Output output = new Output(1024, -1);
        kryo.writeClassAndObject(output, order);

        Object restored = kryo.readClassAndObject(new Input(output.toBytes()));

        assertSame(order.getClass(), restored.getClass());
        assertEquals(order, restored);
    }

    @Test
    void recordAttributeSurvivesRecovery() throws Exception {
        // Kryo keeps the class loader of the thread that first uses it.
        CompletableFuture<Object> restored = new CompletableFuture<>();
        Thread thread =
                new Thread(
                        () -> {
                            try {
                                byte[] state =
                                        ActionStateSerde.serialize(
                                                new ActionState(
                                                        new Event("step", Map.of("order", order))));
                                restored.complete(
                                        ActionStateSerde.deserialize(state)
                                                .getTaskEvent()
                                                .getAttr("order"));
                            } catch (Throwable t) {
                                restored.completeExceptionally(t);
                            }
                        });
        thread.setContextClassLoader(loader);
        thread.start();

        assertEquals(order, restored.get());
    }
}
