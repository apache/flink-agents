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
package org.apache.flink.agents.api.configuration;

import org.apache.commons.lang3.ClassUtils;

import javax.annotation.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Parses initialization arguments against the concrete class's public static final resource
 * options. Declare their owner in a RESOURCE_NAME class constant. A missing key uses its default;
 * an explicit null is accepted only for an optional option without a non-null default.
 */
public abstract class ResourceConfiguration {
    private static final ClassValue<Map<String, ResourceOption<?>>> OPTIONS =
            new ClassValue<>() {
                @Override
                protected Map<String, ResourceOption<?>> computeValue(Class<?> type) {
                    Map<String, ResourceOption<?>> options = new HashMap<>();
                    for (Field field : type.getFields()) {
                        if (field.getType() != ResourceOption.class) {
                            continue;
                        }
                        int modifiers = field.getModifiers();
                        if (!Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers)) {
                            throw new IllegalStateException(
                                    "Expected a static final option: " + field);
                        }
                        try {
                            if (!field.canAccess(null) && !field.trySetAccessible()) {
                                throw new IllegalAccessException(field.toString());
                            }
                            ResourceOption<?> option = (ResourceOption<?>) field.get(null);
                            if (options.putIfAbsent(option.getKey(), option) != null) {
                                throw new IllegalStateException(
                                        "Duplicate resource option: " + option.getKey());
                            }
                        } catch (IllegalAccessException e) {
                            throw new IllegalStateException(
                                    "Cannot read resource option: " + field, e);
                        }
                    }
                    return Map.copyOf(options);
                }
            };

    private final Map<ResourceOption<?>, Object> values = new IdentityHashMap<>();

    protected ResourceConfiguration(Map<String, Object> arguments) {
        Map<String, ResourceOption<?>> options = OPTIONS.get(getClass());
        for (String key : arguments.keySet()) {
            if (key == null || !options.containsKey(key)) {
                throw new IllegalArgumentException("Unknown resource parameter: " + key);
            }
        }
        for (ResourceOption<?> option : options.values()) {
            String key = option.getKey();
            Object value = option.getDefaultValue();
            if (arguments.containsKey(key) || option.isRequired()) {
                value = parse(option, arguments.get(key));
            }
            values.put(option, value);
        }
    }

    @Nullable
    @SuppressWarnings("unchecked")
    private static <T> T parse(ResourceOption<T> option, @Nullable Object raw) {
        if (raw == null) {
            if (option.getDefaultValue() != null) {
                throw new IllegalArgumentException(
                        option.getKey() + ": explicit null is not allowed");
            }
            return option.validate(null);
        }
        Class<?> type = ClassUtils.primitiveToWrapper(option.getType());
        Object value;
        try {
            value = convert(raw, type);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(option.getKey() + ": " + e.getMessage(), e);
        }
        return option.validate((T) value);
    }

    private static Object convert(Object raw, Class<?> type) {
        if (type == Duration.class) {
            return DurationUtils.parse(raw);
        }
        if (type.isInstance(raw)) {
            return raw;
        }
        if (type == String.class) {
            return raw.toString();
        }
        if (type == Float.class) {
            return Float.parseFloat(raw.toString());
        }
        if (type == Double.class) {
            return Double.parseDouble(raw.toString());
        }
        if (type == Boolean.class) {
            String text = raw.toString();
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
            throw new IllegalArgumentException("Expected true or false, got '" + text + "'");
        }
        if (type.isEnum()) {
            String text = raw.toString().toUpperCase(Locale.ROOT);
            Object[] constants = type.getEnumConstants();
            for (Object constant : constants) {
                if (constant.toString().toUpperCase(Locale.ROOT).equals(text)) {
                    return constant;
                }
            }
            throw new IllegalArgumentException(
                    "Expected one of " + Arrays.toString(constants) + ", got '" + raw + "'");
        }
        if (raw instanceof String
                || raw instanceof Byte
                || raw instanceof Short
                || raw instanceof Integer
                || raw instanceof Long
                || raw instanceof BigInteger) {
            if (type == Integer.class) {
                return Integer.parseInt(raw.toString());
            }
            if (type == Long.class) {
                return Long.parseLong(raw.toString());
            }
        }
        // The option validates the runtime type and constraint after conversion.
        return raw;
    }

    /** Returns the parsed value of an option declared by this configuration. */
    @Nullable
    @SuppressWarnings("unchecked")
    public final <T> T get(ResourceOption<T> option) {
        if (!values.containsKey(option)) {
            throw new IllegalArgumentException("Undeclared resource option: " + option.getKey());
        }
        return (T) values.get(option);
    }
}
