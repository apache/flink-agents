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
import org.apache.flink.agenticstreams.api.annotation.Experimental;

/** Memory observation events. An operation setting overrides the master switch. */
@Experimental(since = ApiVersions.V1_0_0)
public class MemoryEventOptions {
    public static final ConfigOption<Boolean> MEMORY_GENERATE_EVENT =
            ConfigOption.builder("memory.generate-event", Boolean.class)
                    .description(
                            "Fallback value for operation-specific memory-event switches that are unset.")
                    .build();

    public static final ConfigOption<Boolean> SHORT_TERM_WRITE =
            ConfigOption.builder("memory.generate-event.short-term-write", Boolean.class)
                    .description(
                            "Emit Events describing short-term memory writes. Overrides "
                                    + "memory.generate-event. If both are unset, defaults to on.")
                    .build();

    public static final ConfigOption<Boolean> SHORT_TERM_READ =
            ConfigOption.builder("memory.generate-event.short-term-read", Boolean.class)
                    .description(
                            "Emit Events describing short-term memory reads. Overrides "
                                    + "memory.generate-event. If both are unset, defaults to off.")
                    .build();

    public static final ConfigOption<Boolean> SENSORY_WRITE =
            ConfigOption.builder("memory.generate-event.sensory-write", Boolean.class)
                    .description(
                            "Emit Events describing sensory memory writes. Overrides "
                                    + "memory.generate-event. If both are unset, defaults to on.")
                    .build();

    public static final ConfigOption<Boolean> SENSORY_READ =
            ConfigOption.builder("memory.generate-event.sensory-read", Boolean.class)
                    .description(
                            "Emit Events describing sensory memory reads. Overrides "
                                    + "memory.generate-event. If both are unset, defaults to off.")
                    .build();

    public static final ConfigOption<Boolean> LONG_TERM_UPDATE =
            ConfigOption.builder("memory.generate-event.long-term-update", Boolean.class)
                    .description(
                            "Emit Events describing long-term memory additions, updates, deletions, and "
                                    + "memory-set deletion. Overrides memory.generate-event. If both are unset, "
                                    + "defaults to on.")
                    .build();

    public static final ConfigOption<Boolean> LONG_TERM_GET =
            ConfigOption.builder("memory.generate-event.long-term-get", Boolean.class)
                    .description(
                            "Emit Events describing long-term memory reads. Overrides "
                                    + "memory.generate-event. If both are unset, defaults to on.")
                    .build();

    public static final ConfigOption<Boolean> LONG_TERM_SEARCH =
            ConfigOption.builder("memory.generate-event.long-term-search", Boolean.class)
                    .description(
                            "Emit Events describing long-term memory searches. Overrides "
                                    + "memory.generate-event. If both are unset, defaults to on.")
                    .build();

    private MemoryEventOptions() {}
}
