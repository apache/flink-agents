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

import org.apache.commons.lang3.ClassUtils;
import org.apache.flink.agenticstreams.api.annotation.Internal;

import java.time.Duration;
import java.util.function.BiFunction;

/** Conversions shared by framework and resource configuration options. */
@Internal
public final class ConfigurationValueConverter {
    private ConfigurationValueConverter() {}

    /** Returns the wrapper class for a primitive type or the original reference type. */
    @SuppressWarnings("unchecked")
    public static <T> Class<T> boxedType(Class<T> type) {
        // A primitive class literal such as int.class has type Class<Integer>.
        return (Class<T>) ClassUtils.primitiveToWrapper(type);
    }

    /**
     * Converts a non-null option value, delegating unmatched types to the caller. Conversion errors
     * never include the supplied value or retain a cause that could contain it.
     */
    public static Object convert(
            Object raw, Class<?> type, BiFunction<Object, Class<?>, Object> fallback) {
        if (type == Duration.class) {
            return DurationUtils.parseValueFree(raw);
        }
        if (type.isInstance(raw)) {
            return raw;
        }
        if (type == String.class) {
            return raw.toString();
        }
        if (type == Integer.class) {
            try {
                return Integer.parseInt(raw.toString());
            } catch (NumberFormatException e) {
                throw new NumberFormatException("expected an integer");
            }
        }
        if (type == Long.class) {
            try {
                return Long.parseLong(raw.toString());
            } catch (NumberFormatException e) {
                throw new NumberFormatException("expected an integer");
            }
        }
        if (type == Float.class) {
            try {
                return Float.parseFloat(raw.toString());
            } catch (NumberFormatException e) {
                throw new NumberFormatException("expected a number");
            }
        }
        if (type == Double.class) {
            try {
                return Double.parseDouble(raw.toString());
            } catch (NumberFormatException e) {
                throw new NumberFormatException("expected a number");
            }
        }
        return fallback.apply(raw, type);
    }
}
