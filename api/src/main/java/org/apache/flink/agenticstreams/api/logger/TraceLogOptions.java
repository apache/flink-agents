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
import org.apache.flink.agenticstreams.api.configuration.ConfigOption;

import java.util.List;

/** Trace log output, target selection and attribute limits. */
@Stable(since = ApiVersions.V1_0_0)
public final class TraceLogOptions {
    public static final ConfigOption<LoggerType> OUTPUT_TYPE =
            ConfigOption.builder("trace-log.output-type", LoggerType.class)
                    .defaultValue(LoggerType.SLF4J)
                    .description(
                            "Trace Log destination. SLF4J uses the Trace Log logger. FILE writes "
                                    + "one file per operator subtask. A nonblank trace-log.base-dir selects "
                                    + "FILE.")
                    .build();

    public static final ConfigOption<String> BASE_DIR =
            ConfigOption.builder("trace-log.base-dir", String.class)
                    .description(
                            "Directory for Trace Log files. A nonblank value selects FILE, "
                                    + "overriding trace-log.output-type. When unset or blank, file output "
                                    + "uses ${java.io.tmpdir}/flink-agents.")
                    .build();

    public static final ConfigOption<Boolean> PRETTY_PRINT =
            ConfigOption.builder("trace-log.pretty-print", Boolean.class)
                    .defaultValue(false)
                    .description(
                            "Write multiline JSON when true, or compact single-line JSON when false. "
                                    + "Applies to both output types.")
                    .build();

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static final ConfigOption<List<TraceLogTarget>> TARGETS =
            (ConfigOption)
                    ConfigOption.builder("trace-log.targets", List.class)
                            .defaultValue(
                                    List.of(
                                            TraceLogTarget.events(TraceLogLevel.STANDARD),
                                            TraceLogTarget.agentRuns(TraceLogLevel.STANDARD)))
                            .description(
                                    "Select Trace Log entities and their recording levels. Each target "
                                            + "requires scope and may specify level. Defaults to events and agent runs at "
                                            + "STANDARD level. An explicit list replaces the default. An empty list "
                                            + "disables recording.")
                            .build();

    public static final ConfigOption<Integer> MAX_STRING_LENGTH =
            ConfigOption.builder("trace-log.standard.max-string-length", Integer.class)
                    .defaultValue(2000)
                    .description(
                            "Maximum characters retained in each attribute string at STANDARD level. A "
                                    + "non-positive value disables this limit. No effect at VERBOSE.")
                    .build();

    public static final ConfigOption<Integer> MAX_ARRAY_ELEMENTS =
            ConfigOption.builder("trace-log.standard.max-array-elements", Integer.class)
                    .defaultValue(20)
                    .description(
                            "Maximum elements retained in each attribute array at STANDARD level. A "
                                    + "non-positive value disables this limit. No effect at VERBOSE.")
                    .build();

    public static final ConfigOption<Integer> MAX_DEPTH =
            ConfigOption.builder("trace-log.standard.max-depth", Integer.class)
                    .defaultValue(5)
                    .description(
                            "Nesting depth at which attribute objects are summarized at STANDARD level. A "
                                    + "non-positive value disables this limit. No effect at VERBOSE.")
                    .build();

    private TraceLogOptions() {}
}
