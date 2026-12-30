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

package org.apache.flink.agenticstreams.api.vectorstores;

import org.apache.flink.agenticstreams.api.annotation.Internal;

import javax.annotation.Nullable;

/**
 * Numeric score conversions. Each connector selects the formula for the value its query returns.
 * Missing inputs and unusable scores return {@code null}.
 */
@Internal
public final class SearchScoreConversions {
    private SearchScoreConversions() {}

    /** Recovers similarity when the backend returns {@code 1 - similarity}. */
    public static @Nullable Float oneMinus(@Nullable Number distance) {
        return distance == null ? null : finiteScore((float) (1.0 - distance.doubleValue()));
    }

    /**
     * Recovers similarity when the backend returns its negative, such as a negative inner product.
     */
    public static @Nullable Float negate(@Nullable Number value) {
        return value == null ? null : finiteScore((float) -value.doubleValue());
    }

    /** Applies {@code 1 / (1 + d)} to a finite, nonnegative distance (including squared L2). */
    public static @Nullable Float reciprocalOfOnePlus(@Nullable Number distance) {
        if (distance == null) {
            return null;
        }
        double d = distance.doubleValue();
        return Double.isFinite(d) && d >= 0 ? (float) (1.0 / (1.0 + d)) : null;
    }

    static @Nullable Float finiteScore(@Nullable Float score) {
        return score != null && Float.isFinite(score) ? score : null;
    }
}
