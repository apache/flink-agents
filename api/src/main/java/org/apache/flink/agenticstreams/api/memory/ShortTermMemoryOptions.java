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

package org.apache.flink.agenticstreams.api.memory;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.ConfigOption;

import java.time.Duration;

/** Configuration options for short-term memory. */
@Stable(since = ApiVersions.V1_0_0)
public final class ShortTermMemoryOptions {
    private ShortTermMemoryOptions() {}

    /**
     * Short-term memory time-to-live. Non-positive values disable expiration. Positive values must
     * be at least 1 ms and are truncated to milliseconds.
     */
    public static final ConfigOption<Duration> SHORT_TERM_MEMORY_STATE_TTL =
            ConfigOption.builder("short-term-memory.state-ttl", Duration.class)
                    .defaultValue(Duration.ZERO)
                    .description(
                            "Short-term memory TTL. Non-positive values disable expiration. "
                                    + "Positive values must be at least 1 ms and are truncated to "
                                    + "milliseconds.")
                    .build();

    /** Update policy for short-term memory TTL, consulted only when TTL is enabled. */
    public static final ConfigOption<TtlUpdate> SHORT_TERM_MEMORY_STATE_TTL_UPDATE_TYPE =
            ConfigOption.builder("short-term-memory.state-ttl.update-type", TtlUpdate.class)
                    .defaultValue(TtlUpdate.ON_READ_AND_WRITE)
                    .description(
                            "When TTL is enabled, refresh expiration on creation and writes "
                                    + "(ON_CREATE_AND_WRITE), or also on reads (ON_READ_AND_WRITE).")
                    .build();

    /**
     * Visibility policy for expired short-term memory state, consulted only when TTL is enabled.
     */
    public static final ConfigOption<TtlVisibility> SHORT_TERM_MEMORY_STATE_TTL_VISIBILITY =
            ConfigOption.builder("short-term-memory.state-ttl.visibility", TtlVisibility.class)
                    .defaultValue(TtlVisibility.NEVER_RETURN_EXPIRED)
                    .description(
                            "When TTL is enabled, never return expired state "
                                    + "(NEVER_RETURN_EXPIRED), or allow it until cleanup "
                                    + "(RETURN_EXPIRED_IF_NOT_CLEANED_UP).")
                    .build();

    /**
     * Opt-in switch attaching a short-term memory value snapshot to {@code agent_run} started
     * records.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public static final ConfigOption<Boolean> SNAPSHOT_ON_RUN_START =
            ConfigOption.builder("short-term-memory.snapshot-on-run-start", Boolean.class)
                    .defaultValue(false)
                    .description(
                            "Attach a short-term memory value snapshot to agent_run started Trace "
                                    + "Log records when agent_run is selected by trace-log.targets. "
                                    + "Scanning short-term memory on each run start adds state-read "
                                    + "overhead and refreshes TTL under ON_READ_AND_WRITE.")
                    .build();

    /** Defines when short-term memory state TTL is refreshed. */
    public enum TtlUpdate {
        ON_CREATE_AND_WRITE,
        ON_READ_AND_WRITE
    }

    /** Defines whether expired short-term memory state can be returned before cleanup. */
    public enum TtlVisibility {
        NEVER_RETURN_EXPIRED,
        RETURN_EXPIRED_IF_NOT_CLEANED_UP
    }
}
