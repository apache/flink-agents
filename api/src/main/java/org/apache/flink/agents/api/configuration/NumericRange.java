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

import javax.annotation.Nullable;

import java.util.Objects;
import java.util.Set;

/** Inclusive bounds for Integer, Long, Float, or Double options. Either endpoint may be omitted. */
public final class NumericRange<T extends Number> extends ValueConstraint<T> {
    private static final Set<Class<? extends Number>> SUPPORTED_BOUND_TYPES =
            Set.of(Integer.class, Long.class, Float.class, Double.class);

    @Nullable private final T minimum;
    @Nullable private final T maximum;
    private final Class<?> boundType;

    private NumericRange(@Nullable T minimum, @Nullable T maximum) {
        this.minimum = minimum;
        this.maximum = maximum;
        boundType = (minimum != null ? minimum : Objects.requireNonNull(maximum)).getClass();
        if (!SUPPORTED_BOUND_TYPES.contains(boundType)) {
            throw new IllegalArgumentException("Expected an Integer, Long, Float, or Double bound");
        }
        if (minimum != null && maximum != null && minimum.getClass() != maximum.getClass()) {
            throw new IllegalArgumentException("Bounds must have the same type");
        }
        if (minimum != null) {
            checkFinite("minimum", minimum);
        }
        if (maximum != null) {
            checkFinite("maximum", maximum);
        }
        if (minimum != null && maximum != null && lessThan(maximum, minimum)) {
            throw new IllegalArgumentException("minimum exceeds maximum");
        }
    }

    public static <T extends Number> NumericRange<T> atLeast(T minimum) {
        return new NumericRange<>(Objects.requireNonNull(minimum), null);
    }

    public static <T extends Number> NumericRange<T> atMost(T maximum) {
        return new NumericRange<>(null, Objects.requireNonNull(maximum));
    }

    public static <T extends Number> NumericRange<T> closed(T minimum, T maximum) {
        return new NumericRange<>(Objects.requireNonNull(minimum), Objects.requireNonNull(maximum));
    }

    @Nullable
    public T getMinimum() {
        return minimum;
    }

    @Nullable
    public T getMaximum() {
        return maximum;
    }

    @Override
    void checkType(String key, Class<?> type) {
        if (boundType != type) {
            throw new IllegalArgumentException(key + ": expected " + type.getName() + " bound");
        }
    }

    @Override
    void validate(String key, T value) {
        checkFinite(key, value);
        if (minimum != null && lessThan(value, minimum)) {
            throw new IllegalArgumentException(key + ": value is below minimum " + minimum);
        }
        if (maximum != null && lessThan(maximum, value)) {
            throw new IllegalArgumentException(key + ": value is above maximum " + maximum);
        }
    }

    private boolean lessThan(T left, T right) {
        if (boundType == Integer.class || boundType == Long.class) {
            return left.longValue() < right.longValue();
        }
        return left.doubleValue() < right.doubleValue();
    }

    private static void checkFinite(String label, Number value) {
        if (!Double.isFinite(value.doubleValue())) {
            throw new IllegalArgumentException(label + ": bounded values must be finite");
        }
    }
}
