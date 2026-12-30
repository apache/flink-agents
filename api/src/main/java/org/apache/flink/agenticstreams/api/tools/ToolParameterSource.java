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
package org.apache.flink.agenticstreams.api.tools;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;

/** Source for a framework-injected tool parameter. */
@Experimental(since = ApiVersions.V1_0_0)
public enum ToolParameterSource {
    CONFIG("config"),
    SENSORY_MEMORY("sensory_memory"),
    SHORT_TERM_MEMORY("short_term_memory");

    private final String value;

    ToolParameterSource(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }

    @JsonCreator
    public static ToolParameterSource fromValue(String value) {
        for (ToolParameterSource source : values()) {
            if (source.value.equals(value) || source.name().equals(value)) {
                return source;
            }
        }
        throw new IllegalArgumentException("Unknown tool parameter source: " + value);
    }
}
