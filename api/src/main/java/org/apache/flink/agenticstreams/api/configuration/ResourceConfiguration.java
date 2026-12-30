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
package org.apache.flink.agenticstreams.api.configuration;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;

import javax.annotation.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Parses initialization arguments against the concrete class's public static final resource
 * options. Declare their owner in a RESOURCE_NAME class constant. A missing key uses its default;
 * an explicit null is accepted only for an optional option without a non-null default. String
 * options require string inputs.
 */
@Stable(since = ApiVersions.V1_0_0)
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

    /**
     * Converts and validates a supplied value, including a per-call override, using the same rules
     * as resource initialization. A null argument counts as an explicit null.
     */
    @Internal
    @Nullable
    @SuppressWarnings("unchecked")
    public static <T> T parse(ResourceOption<T> option, @Nullable Object raw) {
        if (raw == null) {
            if (option.getDefaultValue() != null) {
                throw new IllegalArgumentException(
                        option.getKey() + ": explicit null is not allowed");
            }
            return option.validate(null);
        }
        Object value;
        try {
            value = convert(raw, ConfigurationValueConverter.boxedType(option.getType()));
        } catch (IllegalArgumentException e) {
            // Conversion errors are value-free and are not chained so no cause can expose input.
            throw new IllegalArgumentException(option.getKey() + ": " + e.getMessage());
        }
        return option.validate((T) value);
    }

    private static Object convert(Object raw, Class<?> type) {
        if (type == String.class && !(raw instanceof String)) {
            throw new IllegalArgumentException("expected a string");
        }
        if ((type == Integer.class || type == Long.class)
                && !(raw instanceof String
                        || raw instanceof Byte
                        || raw instanceof Short
                        || raw instanceof Integer
                        || raw instanceof Long
                        || raw instanceof BigInteger)) {
            return raw; // The option reports the type mismatch during validation.
        }
        return ConfigurationValueConverter.convert(
                raw, type, ResourceConfiguration::convertOtherValue);
    }

    private static Object convertOtherValue(Object raw, Class<?> type) {
        if (type == Boolean.class) {
            String text = raw.toString();
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
            throw new IllegalArgumentException("expected true or false");
        }
        if (type.isEnum()) {
            String text = raw.toString();
            for (Object constant : type.getEnumConstants()) {
                if (((Enum<?>) constant).name().equalsIgnoreCase(text)) {
                    return constant;
                }
            }
            throw new IllegalArgumentException(
                    "expected one of "
                            + Arrays.stream(type.getEnumConstants())
                                    .map(constant -> ((Enum<?>) constant).name())
                                    .collect(Collectors.joining(", ", "[", "]")));
        }
        return raw;
    }

    /**
     * Returns the parsed value for the exact option instance declared by this class or a
     * superclass.
     *
     * @throws IllegalArgumentException if the instance is undeclared, even if its key matches a
     *     declared option
     */
    @Nullable
    @SuppressWarnings("unchecked")
    public final <T> T get(ResourceOption<T> option) {
        if (!values.containsKey(option)) {
            throw new IllegalArgumentException("Undeclared resource option: " + option.getKey());
        }
        return (T) values.get(option);
    }
}
