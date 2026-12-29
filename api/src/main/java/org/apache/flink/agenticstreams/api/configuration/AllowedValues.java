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
import org.apache.flink.agenticstreams.api.annotation.Stable;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/** Restricts a String, Integer, Long, or enum option to a nonempty set of values of its type. */
@Stable(since = ApiVersions.V1_0_0)
public final class AllowedValues<T> extends ValueConstraint<T> {
    private static final Set<Class<?>> SUPPORTED_SCALAR_TYPES =
            Set.of(String.class, Integer.class, Long.class);

    private final Set<T> values;
    private final Class<?> valueType;

    public AllowedValues(Set<T> values) {
        if (values.isEmpty()) {
            throw new IllegalArgumentException("Allowed values must be nonempty");
        }
        valueType = typeOf(values.iterator().next());
        Set<T> copy = new LinkedHashSet<>();
        for (T value : values) {
            if (typeOf(value) != valueType) {
                throw new IllegalArgumentException("Allowed values must have the same type");
            }
            copy.add(value);
        }
        this.values = Collections.unmodifiableSet(copy);
    }

    private static Class<?> typeOf(Object value) {
        if (value instanceof Enum<?>) {
            return ((Enum<?>) value).getDeclaringClass();
        }
        if (value != null && SUPPORTED_SCALAR_TYPES.contains(value.getClass())) {
            return value.getClass();
        }
        throw new IllegalArgumentException("Expected a String, Integer, Long, or enum member");
    }

    @Override
    void checkType(String key, Class<?> type) {
        if (valueType != type) {
            throw new IllegalArgumentException(
                    key + ": expected allowed values of type " + type.getName());
        }
    }

    public Set<T> getValues() {
        return values;
    }

    @Override
    void validate(String key, T value) {
        if (!values.contains(value)) {
            String allowed =
                    values.stream()
                            .map(
                                    choice ->
                                            choice instanceof Enum<?>
                                                    ? ((Enum<?>) choice).name()
                                                    : String.valueOf(choice))
                            .collect(Collectors.joining(", ", "[", "]"));
            throw new IllegalArgumentException(key + ": expected one of " + allowed);
        }
    }
}
