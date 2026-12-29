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

package org.apache.flink.agenticstreams.api.utils;

import org.apache.flink.agenticstreams.api.annotation.Internal;

import javax.annotation.Nullable;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Copies JSON scalars, lists and string-keyed maps, rejecting invalid values with their path. */
@Internal
public final class JsonValueCopy {
    private JsonValueCopy() {}

    @Nullable
    public static Object copy(@Nullable Object value, String path, boolean readOnly) {
        return copy(value, path, readOnly, new IdentityHashMap<>());
    }

    @Nullable
    private static Object copy(
            @Nullable Object value,
            String path,
            boolean readOnly,
            IdentityHashMap<Object, Boolean> visiting) {
        if (value == null || value instanceof String || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long
                || value instanceof BigInteger
                || value instanceof BigDecimal) {
            return value;
        }
        if ((value instanceof Double && Double.isFinite((Double) value))
                || (value instanceof Float && Float.isFinite((Float) value))) {
            return value;
        }
        if (value instanceof Map || value instanceof List) {
            if (visiting.put(value, Boolean.TRUE) != null) {
                throw new IllegalArgumentException(path + " must not contain a cycle");
            }
            try {
                if (value instanceof Map) {
                    Map<String, Object> result = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                        if (!(entry.getKey() instanceof String)) {
                            throw new IllegalArgumentException(
                                    path + " requires string object keys");
                        }
                        String key = (String) entry.getKey();
                        result.put(
                                key, copy(entry.getValue(), path + "." + key, readOnly, visiting));
                    }
                    return readOnly ? Collections.unmodifiableMap(result) : result;
                }
                List<Object> result = new ArrayList<>();
                for (Object item : (List<?>) value) {
                    result.add(copy(item, path + "[" + result.size() + "]", readOnly, visiting));
                }
                return readOnly ? Collections.unmodifiableList(result) : result;
            } finally {
                visiting.remove(value);
            }
        }
        throw new IllegalArgumentException(path + " must be finite JSON content");
    }
}
