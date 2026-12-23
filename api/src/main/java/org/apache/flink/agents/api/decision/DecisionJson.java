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

package org.apache.flink.agents.api.decision;

import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.utils.JsonValueCopy;

import javax.annotation.Nullable;

import java.math.BigInteger;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Validates and snapshots JSON content used by decision requests and results. */
@Internal
public final class DecisionJson {
    private DecisionJson() {}

    /** Kryo populates collections in place. Keep read-only wrappers out of the stored graph. */
    @Nullable
    public static Object copyForState(@Nullable Object value, String path) {
        return JsonValueCopy.copy(value, path, false);
    }

    /** Return a deeply read-only JSON snapshot to the caller. */
    @Nullable
    public static Object copy(@Nullable Object value, String path) {
        return JsonValueCopy.copy(value, path, true);
    }

    // Choice descriptions have string keys, but score legends have integer keys.
    static <K> Map<K, Object> readOnlyDescriptions(Map<K, Object> descriptions) {
        Map<K, Object> result = new LinkedHashMap<>();
        descriptions.forEach((key, value) -> result.put(key, copy(value, "description")));
        return Collections.unmodifiableMap(result);
    }

    static String string(@Nullable Object value, String field) {
        if (!(value instanceof String)) {
            throw new IllegalArgumentException(field + " must be a string");
        }
        return (String) value;
    }

    @Nullable
    static String optionalString(@Nullable Object value, String field) {
        return value == null ? null : string(value, field);
    }

    @Nullable
    static Long optionalTokenCount(@Nullable Object value, String field) {
        if (value == null) {
            return null;
        }
        if (value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long) {
            return ((Number) value).longValue();
        }
        if (value instanceof BigInteger) {
            try {
                return ((BigInteger) value).longValueExact();
            } catch (ArithmeticException ignored) {
                // Reject token counts that cannot be represented by a long.
            }
        }
        throw new IllegalArgumentException(field + " must be a 64-bit integer");
    }

    static double number(@Nullable Object value, String field) {
        if (!(value instanceof Number)) {
            throw new IllegalArgumentException(field + " must be a number");
        }
        return ((Number) value).doubleValue();
    }

    @Nullable
    static Double optionalNumber(@Nullable Object value, String field) {
        return value == null ? null : number(value, field);
    }

    static int index(@Nullable Object value) {
        if (!(value instanceof Integer) || (Integer) value < 0) {
            throw new IllegalArgumentException("level index must be a nonnegative integer");
        }
        return (Integer) value;
    }

    static int indexKey(String key) {
        try {
            int index = Integer.parseInt(key);
            if (index >= 0 && Integer.toString(index).equals(key)) {
                return index;
            }
        } catch (NumberFormatException ignored) {
            // Reject representations that cannot denote a supported level index.
        }
        throw new IllegalArgumentException("level index key must be a nonnegative integer: " + key);
    }

    static void requireProbability(double probability, String field) {
        if (!Double.isFinite(probability) || probability < 0 || probability > 1) {
            throw new IllegalArgumentException(field + " must be finite and between 0 and 1");
        }
    }
}
