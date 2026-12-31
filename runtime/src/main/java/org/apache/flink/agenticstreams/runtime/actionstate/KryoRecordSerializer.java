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
import com.esotericsoftware.kryo.Serializer;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import org.apache.flink.annotation.Internal;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Lets the Kryo version of Flink 1.20 handle Java records. It reads the components through their
 * accessors and restores the record through its canonical constructor.
 *
 * <p>Records are looked up by reflection because this module targets Java 11.
 */
@Internal
public final class KryoRecordSerializer extends Serializer<Object> {

    private final Method[] accessors;
    private final Constructor<?> constructor;

    /** Called by Kryo, once per record class. */
    public KryoRecordSerializer(Kryo kryo, Class<?> recordClass) {
        try {
            Object[] components =
                    (Object[]) Class.class.getMethod("getRecordComponents").invoke(recordClass);
            accessors = new Method[components.length];
            Class<?>[] types = new Class<?>[components.length];
            for (int i = 0; i < components.length; i++) {
                Class<?> component = components[i].getClass();
                accessors[i] = (Method) component.getMethod("getAccessor").invoke(components[i]);
                accessors[i].setAccessible(true);
                types[i] = (Class<?>) component.getMethod("getType").invoke(components[i]);
            }
            constructor = recordClass.getDeclaredConstructor(types);
            constructor.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("Cannot inspect record " + recordClass, e);
        }
    }

    /** Registers this serializer if records exist and Kryo cannot handle them itself. */
    static void registerIfNeeded(SerializerConfigImpl config) {
        Class<?> record = findClass("java.lang.Record");
        if (record != null
                && findClass("com.esotericsoftware.kryo.serializers.RecordSerializer") == null) {
            config.addDefaultKryoSerializer(record, KryoRecordSerializer.class);
        }
    }

    private static Class<?> findClass(String name) {
        try {
            return Class.forName(name, false, Kryo.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    @Override
    public void write(Kryo kryo, Output output, Object value) {
        for (Method accessor : accessors) {
            try {
                kryo.writeClassAndObject(output, accessor.invoke(value));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot read record " + value.getClass(), e);
            }
        }
    }

    @Override
    public Object read(Kryo kryo, Input input, Class<?> type) {
        Object[] values = new Object[accessors.length];
        for (int i = 0; i < values.length; i++) {
            values[i] = kryo.readClassAndObject(input);
        }
        try {
            return constructor.newInstance(values);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot create record " + type, e);
        }
    }
}
