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
import org.apache.flink.agenticstreams.api.annotation.Stable;

/** External action state store configuration. */
@Stable(since = ApiVersions.V1_0_0)
public final class ActionStateStoreOptions {

    /** What restore does when the stored Action state can't be reused. */
    @Experimental(inProgress = true)
    public enum ActionStateReuseMode {
        /** Fail the restore instead of running the affected Actions again. */
        STRICT,
        /** Log a warning, ignore the stored records and run the affected Actions again. */
        BEST_EFFORT
    }

    public static final ConfigOption<String> BACKEND =
            ConfigOption.builder("action-state-store.backend", String.class)
                    .description(
                            "Action State Store backend. Use kafka or fluss (case-insensitive). "
                                    + "When unset, no external Action State Store is enabled. An unknown "
                                    + "backend fails initialization.")
                    .build();

    public static final ConfigOption<String> KAFKA_BOOTSTRAP_SERVERS =
            ConfigOption.builder("action-state-store.kafka.bootstrap-servers", String.class)
                    .defaultValue("localhost:9092")
                    .description("Bootstrap servers for the Kafka Action State Store.")
                    .build();

    public static final ConfigOption<String> KAFKA_TOPIC =
            ConfigOption.builder("action-state-store.kafka.topic", String.class)
                    .description(
                            "Topic storing Action state. Required when action-state-store.backend is "
                                    + "kafka.")
                    .build();

    public static final ConfigOption<Integer> KAFKA_NUM_PARTITIONS =
            ConfigOption.builder("action-state-store.kafka.num-partitions", Integer.class)
                    .defaultValue(64)
                    .description(
                            "Partition count for a new Kafka data topic. Use -1 for the broker "
                                    + "default or a positive integer. Does not change an existing topic.")
                    .build();

    public static final ConfigOption<Integer> KAFKA_REPLICATION_FACTOR =
            ConfigOption.builder("action-state-store.kafka.replication-factor", Integer.class)
                    .defaultValue(1)
                    .description(
                            "Replication factor for a new data topic. Use -1 for the broker "
                                    + "default or 1 to 32767. Creating a cleanup control topic requires a "
                                    + "positive value. Does not change an existing topic.")
                    .build();

    public static final ConfigOption<Boolean> KAFKA_TOMBSTONE_ENABLED =
            ConfigOption.builder("action-state-store.kafka.tombstone-enabled", Boolean.class)
                    .defaultValue(false)
                    .description(
                            "Write deletion markers for execution records covered by completed "
                                    + "checkpoints. Enabling this may cause completed Actions to run again "
                                    + "when restoring older checkpoints or savepoints. Mutually exclusive "
                                    + "with action-state-store.kafka.cleanup-control-topic.")
                    .build();

    public static final ConfigOption<String> KAFKA_CLEANUP_CONTROL_TOPIC =
            ConfigOption.builder("action-state-store.kafka.cleanup-control-topic", String.class)
                    .description(
                            "Separate topic containing committed checkpoint-aligned cleanup "
                                    + "boundaries. When configured, recovery rejects points requiring data "
                                    + "below the boundary. Mutually exclusive with "
                                    + "action-state-store.kafka.tombstone-enabled=true. Use a compacted "
                                    + "topic with one partition, distinct from the data topic.")
                    .build();

    public static final ConfigOption<String> FLUSS_BOOTSTRAP_SERVERS =
            ConfigOption.builder("action-state-store.fluss.bootstrap-servers", String.class)
                    .defaultValue("localhost:9123")
                    .description("Bootstrap servers for the Fluss Action State Store.")
                    .build();

    public static final ConfigOption<String> FLUSS_DATABASE =
            ConfigOption.builder("action-state-store.fluss.database", String.class)
                    .defaultValue("flink_agents")
                    .description("Database containing the Action State Store table.")
                    .build();

    public static final ConfigOption<String> FLUSS_TABLE =
            ConfigOption.builder("action-state-store.fluss.table", String.class)
                    .description(
                            "Append-only log table storing Action state. Required when "
                                    + "action-state-store.backend is fluss.")
                    .build();

    public static final ConfigOption<Integer> FLUSS_NUM_BUCKETS =
            ConfigOption.builder("action-state-store.fluss.num-buckets", Integer.class)
                    .defaultValue(64)
                    .description(
                            "Positive number of buckets when creating the table. Does not change "
                                    + "an existing table.")
                    .constraint(NumericRange.atLeast(1))
                    .build();

    public static final ConfigOption<String> FLUSS_SECURITY_PROTOCOL =
            ConfigOption.builder("action-state-store.fluss.security-protocol", String.class)
                    .defaultValue("PLAINTEXT")
                    .description(
                            "Fluss client authentication protocol: PLAINTEXT (no authentication) or SASL "
                                    + "(SASL/PLAIN authentication), case-insensitive.")
                    .build();

    public static final ConfigOption<String> FLUSS_SASL_MECHANISM =
            ConfigOption.builder("action-state-store.fluss.sasl.mechanism", String.class)
                    .defaultValue("PLAIN")
                    .description(
                            "SASL mechanism used when action-state-store.fluss.security-protocol is SASL. "
                                    + "Use PLAIN for SASL/PLAIN authentication.")
                    .build();

    public static final ConfigOption<String> FLUSS_SASL_JAAS_CONFIG =
            ConfigOption.builder("action-state-store.fluss.sasl.jaas-config", String.class)
                    .description(
                            "JAAS configuration for Fluss SASL authentication. Takes precedence over "
                                    + "action-state-store.fluss.sasl.username and "
                                    + "action-state-store.fluss.sasl.password.")
                    .build();

    public static final ConfigOption<String> FLUSS_SASL_USERNAME =
            ConfigOption.builder("action-state-store.fluss.sasl.username", String.class)
                    .description(
                            "Username for SASL/PLAIN authentication. Set together with "
                                    + "action-state-store.fluss.sasl.password when "
                                    + "action-state-store.fluss.sasl.jaas-config is unset.")
                    .build();

    public static final ConfigOption<String> FLUSS_SASL_PASSWORD =
            ConfigOption.builder("action-state-store.fluss.sasl.password", String.class)
                    .description(
                            "Password for SASL/PLAIN authentication. Set together with "
                                    + "action-state-store.fluss.sasl.username when "
                                    + "action-state-store.fluss.sasl.jaas-config is unset.")
                    .build();

    @Experimental(inProgress = true)
    public static final ConfigOption<ActionStateReuseMode> REUSE_MODE =
            ConfigOption.builder("action-state-store.reuse-mode", ActionStateReuseMode.class)
                    .defaultValue(ActionStateReuseMode.STRICT)
                    .description(
                            "Behavior when restore finds that the stored Action state can't be "
                                    + "reused, for example because the needed records were deleted "
                                    + "or can't be read. STRICT fails the job. BEST_EFFORT logs a "
                                    + "warning, ignores the stored records and runs the affected "
                                    + "Actions again, which can repeat their side effects. Has no "
                                    + "effect when action-state-store.backend is unset.")
                    .build();

    private ActionStateStoreOptions() {}
}
