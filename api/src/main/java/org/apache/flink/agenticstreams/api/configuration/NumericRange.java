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

import javax.annotation.Nullable;

import java.util.Objects;
import java.util.Set;

/**
 * Bounds for Integer, Long, Float, or Double options. The factory method determines which bounds
 * are inclusive.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class NumericRange<T extends Number> extends ValueConstraint<T> {
    private static final Set<Class<? extends Number>> SUPPORTED_BOUND_TYPES =
            Set.of(Integer.class, Long.class, Float.class, Double.class);

    @Nullable private final T minimum;
    @Nullable private final T maximum;
    private final boolean minimumInclusive;
    private final boolean maximumInclusive;
    private final Class<?> boundType;

    private NumericRange(
            @Nullable T minimum,
            @Nullable T maximum,
            boolean minimumInclusive,
            boolean maximumInclusive) {
        this.minimumInclusive = minimumInclusive;
        this.maximumInclusive = maximumInclusive;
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
        if (minimum != null && maximum != null) {
            int order = compare(minimum, maximum);
            if (order > 0) {
                throw new IllegalArgumentException("minimum exceeds maximum");
            }
            if (order == 0 && (!minimumInclusive || !maximumInclusive)) {
                throw new IllegalArgumentException("Equal bounds must both be inclusive");
            }
        }
    }

    /** Returns the range {@code x >= minimum}. */
    public static <T extends Number> NumericRange<T> atLeast(T minimum) {
        return new NumericRange<>(Objects.requireNonNull(minimum), null, true, true);
    }

    /** Returns the range {@code x > minimum}. */
    public static <T extends Number> NumericRange<T> greaterThan(T minimum) {
        return new NumericRange<>(Objects.requireNonNull(minimum), null, false, true);
    }

    /** Returns the range {@code x <= maximum}. */
    public static <T extends Number> NumericRange<T> atMost(T maximum) {
        return new NumericRange<>(null, Objects.requireNonNull(maximum), true, true);
    }

    /** Returns the range {@code x < maximum}. */
    public static <T extends Number> NumericRange<T> lessThan(T maximum) {
        return new NumericRange<>(null, Objects.requireNonNull(maximum), true, false);
    }

    /** Returns the range {@code minimum <= x <= maximum}. */
    public static <T extends Number> NumericRange<T> closed(T minimum, T maximum) {
        return new NumericRange<>(
                Objects.requireNonNull(minimum), Objects.requireNonNull(maximum), true, true);
    }

    /** Returns the range {@code minimum < x < maximum}. */
    public static <T extends Number> NumericRange<T> open(T minimum, T maximum) {
        return new NumericRange<>(
                Objects.requireNonNull(minimum), Objects.requireNonNull(maximum), false, false);
    }

    /** Returns the range {@code minimum <= x < maximum}. */
    public static <T extends Number> NumericRange<T> closedOpen(T minimum, T maximum) {
        return new NumericRange<>(
                Objects.requireNonNull(minimum), Objects.requireNonNull(maximum), true, false);
    }

    /** Returns the range {@code minimum < x <= maximum}. */
    public static <T extends Number> NumericRange<T> openClosed(T minimum, T maximum) {
        return new NumericRange<>(
                Objects.requireNonNull(minimum), Objects.requireNonNull(maximum), false, true);
    }

    @Nullable
    public T getMinimum() {
        return minimum;
    }

    public boolean isMinimumInclusive() {
        return minimumInclusive;
    }

    @Nullable
    public T getMaximum() {
        return maximum;
    }

    public boolean isMaximumInclusive() {
        return maximumInclusive;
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
        if (minimum != null) {
            int order = compare(value, minimum);
            if (order < 0) {
                throw new IllegalArgumentException(key + ": value is below minimum " + minimum);
            }
            if (order == 0 && !minimumInclusive) {
                throw new IllegalArgumentException(
                        key + ": value equals excluded minimum " + minimum);
            }
        }
        if (maximum != null) {
            int order = compare(value, maximum);
            if (order > 0) {
                throw new IllegalArgumentException(key + ": value is above maximum " + maximum);
            }
            if (order == 0 && !maximumInclusive) {
                throw new IllegalArgumentException(
                        key + ": value equals excluded maximum " + maximum);
            }
        }
    }

    private int compare(T left, T right) {
        if (boundType == Integer.class || boundType == Long.class) {
            return Long.compare(left.longValue(), right.longValue());
        }
        double leftValue = left.doubleValue();
        double rightValue = right.doubleValue();
        // Both signed zeros denote the same interval endpoint.
        return leftValue == rightValue ? 0 : Double.compare(leftValue, rightValue);
    }

    private static void checkFinite(String label, Number value) {
        if (!Double.isFinite(value.doubleValue())) {
            throw new IllegalArgumentException(label + ": bounded values must be finite");
        }
    }
}
