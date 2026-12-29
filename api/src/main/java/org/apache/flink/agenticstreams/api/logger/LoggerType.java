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

package org.apache.flink.agenticstreams.api.logger;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;

/**
 * Enumeration of built-in TraceLogger types.
 *
 * <p>Each {@code LoggerType} corresponds to a built-in {@link TraceLogger} implementation
 * registered with the {@link TraceLoggerFactory}. The {@link #getType()} string is the identifier
 * used by the factory registry, the configuration system, and {@link
 * TraceLoggerConfig#getLoggerType()}.
 */
@Stable(since = ApiVersions.V1_0_0)
public enum LoggerType {
    /** SLF4J-based trace logger; outputs to Flink Web UI via log4j2. */
    SLF4J("slf4j"),

    /** File-based trace logger; writes trace records to per-subtask log files. */
    FILE("file");

    private final String type;

    LoggerType(String type) {
        this.type = type;
    }

    /**
     * Gets the string identifier used to register and look up this logger type in {@link
     * TraceLoggerFactory}.
     *
     * @return the logger type identifier
     */
    public String getType() {
        return type;
    }

    /**
     * Resolves a {@link LoggerType} from its string identifier.
     *
     * @param type the logger type identifier (e.g., "slf4j", "file")
     * @return the matching {@link LoggerType}
     * @throws IllegalArgumentException if no matching type exists
     */
    public static LoggerType fromType(String type) {
        if (type == null) {
            throw new IllegalArgumentException("Logger type cannot be null");
        }
        String trimmed = type.trim();
        for (LoggerType value : values()) {
            if (value.type.equalsIgnoreCase(trimmed)) {
                return value;
            }
        }
        throw new IllegalArgumentException("Unknown logger type: " + type);
    }
}
