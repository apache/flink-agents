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

/** Rejects empty and whitespace-only strings without trimming the supplied value. */
@Stable(since = ApiVersions.V1_0_0)
public final class NonBlank extends ValueConstraint<String> {
    @Override
    void checkType(String key, Class<?> type) {
        if (type != String.class) {
            throw new IllegalArgumentException(key + ": NonBlank requires a string option");
        }
    }

    @Override
    void validate(String key, String value) {
        if (value.isBlank()) {
            throw new IllegalArgumentException(key + ": value must not be blank");
        }
    }
}
