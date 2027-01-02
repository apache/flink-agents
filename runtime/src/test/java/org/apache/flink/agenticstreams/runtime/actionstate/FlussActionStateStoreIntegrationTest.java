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
package org.apache.flink.agenticstreams.runtime.actionstate;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.fluss.client.Connection;
import org.apache.fluss.client.ConnectionFactory;
import org.apache.fluss.client.admin.Admin;
import org.apache.fluss.client.table.Table;
import org.apache.fluss.client.table.writer.AppendWriter;
import org.apache.fluss.metadata.TableInfo;
import org.apache.fluss.metadata.TablePath;
import org.apache.fluss.row.BinaryString;
import org.apache.fluss.row.GenericRow;
import org.apache.fluss.server.testutils.FlussClusterExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.FLUSS_BOOTSTRAP_SERVERS;
import static org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.FLUSS_DATABASE;
import static org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.FLUSS_NUM_BUCKETS;
import static org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions.FLUSS_TABLE;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.createKeyEncoder;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.generateKey;
import static org.apache.flink.agenticstreams.runtime.utils.TestEvents.occurrence;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Integration tests for {@link FlussActionStateStore} against an embedded Fluss cluster. */
public class FlussActionStateStoreIntegrationTest {

    private static final String TEST_DATABASE = "test_flink_agents";
    private static final String TEST_TABLE = "action_state_it";
    private static final String TEST_KEY = "test-key";
    private static final int MAX_PARALLELISM = 128;

    @RegisterExtension
    static final FlussClusterExtension FLUSS_CLUSTER =
            FlussClusterExtension.builder().setNumOfTabletServers(1).build();

    private FlussActionStateStore store;
    private Action testAction;
    private Event testEvent;

    @BeforeEach
    void setUp() throws Exception {
        AgentConfiguration config = createAgentConfiguration();
        store = new FlussActionStateStore(config, createKeyEncoder(MAX_PARALLELISM));

        // Wait for table to be ready in the cluster
        waitForTableReady();

        testAction = new NoOpAction("test-action");
        testEvent = occurrence(new InputEvent("test-data"));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void testWritesAndPruningAcrossSequenceNumbers() throws Exception {
        assertThat(store.get(TEST_KEY, 1L, testAction, testEvent)).isNull();
        InputEvent second = occurrence(new InputEvent("second"));
        store.put(TEST_KEY, 1L, testAction, testEvent, new ActionState(testEvent));
        store.put(TEST_KEY, 2L, testAction, testEvent, new ActionState(second));
        store.put(TEST_KEY, 3L, testAction, testEvent, new ActionState(testEvent));
        InputEvent updated = occurrence(new InputEvent("updated"));
        store.put(TEST_KEY, 3L, testAction, testEvent, new ActionState(updated));
        assertThat(store.get(TEST_KEY, 1L, testAction, testEvent).getTaskEvent())
                .isEqualTo(testEvent);
        ActionState secondState = store.get(TEST_KEY, 2L, testAction, testEvent);
        assertThat(secondState.getTaskEvent()).isEqualTo(second);
        assertThat(secondState.isCompleted()).isFalse();
        assertThat(store.get(TEST_KEY, 3L, testAction, testEvent).getTaskEvent())
                .isEqualTo(updated);

        store.pruneState(TEST_KEY, 2L);
        // Look up the survivor first. A miss also invalidates later sequences.
        assertThat(store.get(TEST_KEY, 3L, testAction, testEvent).getTaskEvent())
                .isEqualTo(updated);
        assertThat(store.get(TEST_KEY, 2L, testAction, testEvent)).isNull();
        assertThat(store.get(TEST_KEY, 1L, testAction, testEvent)).isNull();
    }

    // ==================== Recovery ====================

    @Test
    @SuppressWarnings("unchecked")
    void testRecoveryMarkerReturnsBucketOffsets() {
        Object marker = store.getRecoveryMarker();
        assertThat(marker).isNotNull();
        assertThat(marker).isInstanceOf(Map.class);
        Map<Integer, Long> bucketOffsets = (Map<Integer, Long>) marker;
        // With 1 bucket configured, we should have exactly 1 entry
        assertThat(bucketOffsets).hasSize(1);
        assertThat(bucketOffsets).containsKey(0);
        assertThat(bucketOffsets.get(0)).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void testRebuildStateWithEmptyMarkersSkipsRebuild() throws Exception {
        store.put(TEST_KEY, 1L, testAction, testEvent, new ActionState(testEvent));

        // rebuildState with empty markers should skip rebuild (aligned with Kafka backend)
        store.rebuildState(Collections.emptyList());

        // The in-memory cache is not cleared when rebuild is skipped,
        // so the state should still be accessible
        assertThat(store.get(TEST_KEY, 1L, testAction, testEvent)).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void testRebuildStateWithRecoveryMarkers() throws Exception {
        store.put(TEST_KEY, 1L, testAction, testEvent, new ActionState(testEvent));

        // Capture recovery marker after writing data (simulates checkpoint boundary)
        Object marker = store.getRecoveryMarker();

        // Write more data after the marker (simulates writes between checkpoint and crash)
        store.put(TEST_KEY, 2L, testAction, testEvent, new ActionState(testEvent));

        InputEvent updated = occurrence(new InputEvent("updated"));
        store.put(TEST_KEY, 2L, testAction, testEvent, new ActionState(updated));

        // Close to ensure all writes are fully committed before recovery
        store.close();

        // Simulate recovery: new store instance
        FlussActionStateStore recoveredStore =
                new FlussActionStateStore(
                        createAgentConfiguration(), createKeyEncoder(MAX_PARALLELISM));
        try {
            // Rebuild using the marker; should replay from marker offset to current end
            recoveredStore.rebuildState(List.of(marker));

            // Check surviving entry first: get() with a missing key triggers divergence cleanup
            // that removes entries with higher seqNums (same as Kafka backend behavior).
            // Data written after the marker should be recovered
            assertThat(recoveredStore.get(TEST_KEY, 2L, testAction, testEvent).getTaskEvent())
                    .isEqualTo(updated);
            // A still-cached pending state is refreshed into the checkpoint's replay window.
            assertThat(recoveredStore.get(TEST_KEY, 1L, testAction, testEvent)).isNotNull();
        } finally {
            recoveredStore.close();
            // Prevent double-close in tearDown
            store = null;
        }
    }

    @Test
    void testRebuildStateRejectsMalformedFieldsBeforeOwnershipFiltering() throws Exception {
        Object marker = store.getRecoveryMarker();
        String legacyKey = "0_1_event-uuid_action-uuid_business-key";
        TablePath tablePath = TablePath.of(TEST_DATABASE, TEST_TABLE);
        try (Connection connection =
                        ConnectionFactory.createConnection(FLUSS_CLUSTER.getClientConfig());
                Table table = connection.getTable(tablePath)) {
            AppendWriter writer = table.newAppend().createWriter();
            writer.append(
                            GenericRow.of(
                                    BinaryString.fromString(legacyKey),
                                    ActionStateSerde.serialize(new ActionState(testEvent)),
                                    BinaryString.fromString("legacy-key")))
                    .get();
            writer.flush();
        }

        store.close();
        store = null;
        FlussActionStateStore recoveredStore =
                new FlussActionStateStore(
                        createAgentConfiguration(), createKeyEncoder(MAX_PARALLELISM));
        try {
            recoveredStore.setOwnershipFilter(keyGroup -> false);

            Throwable failure = catchThrowable(() -> recoveredStore.rebuildState(List.of(marker)));

            assertThat(failure)
                    .isInstanceOf(ActionStateReuseException.class)
                    .cause()
                    .cause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Invalid event UUID")
                    .hasMessageContaining(legacyKey);
        } finally {
            recoveredStore.close();
        }
    }

    @Test
    void testRebuildStateReportsUnreadablePayloadAsReuseFailure() throws Exception {
        Object marker = store.getRecoveryMarker();
        String stateKey = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        TablePath tablePath = TablePath.of(TEST_DATABASE, TEST_TABLE);
        try (Connection connection =
                        ConnectionFactory.createConnection(FLUSS_CLUSTER.getClientConfig());
                Table table = connection.getTable(tablePath)) {
            AppendWriter writer = table.newAppend().createWriter();
            writer.append(
                            GenericRow.of(
                                    BinaryString.fromString(stateKey),
                                    "not an action state".getBytes(StandardCharsets.UTF_8),
                                    BinaryString.fromString("unreadable-payload")))
                    .get();
            writer.flush();
        }

        store.close();
        store = null;
        FlussActionStateStore recoveredStore =
                new FlussActionStateStore(
                        createAgentConfiguration(), createKeyEncoder(MAX_PARALLELISM));
        try {
            Throwable failure = catchThrowable(() -> recoveredStore.rebuildState(List.of(marker)));

            assertThat(failure)
                    .isInstanceOf(ActionStateReuseException.class)
                    .cause()
                    .isInstanceOf(ActionStateReuseException.class)
                    .hasMessageStartingWith("Cannot read the Fluss action-state record in bucket")
                    .cause()
                    .hasMessage("Failed to deserialize ActionState");
        } finally {
            recoveredStore.close();
        }
    }

    /**
     * Reproduces the orphan-state leak fix: after recovery, a subtask must keep only the keys it
     * owns and drop keys owned by other subtasks. Here "A" is owned and "B" is foreign, so the
     * rebuilt cache must contain "A" but not "B".
     */
    @Test
    @SuppressWarnings("unchecked")
    void testRebuildStateFiltersForeignKeys() throws Exception {
        // Capture the recovery marker before any writes so the replay window covers the writes
        // below (simulates a checkpoint taken before the actions were recorded).
        Object marker = store.getRecoveryMarker();

        store.put("A", 1L, testAction, testEvent, new ActionState(testEvent));
        store.put("B", 1L, testAction, testEvent, new ActionState(testEvent));
        store.close();

        // Simulate recovery into a new store instance that owns only key "A".
        FlussActionStateStore recoveredStore =
                new FlussActionStateStore(
                        createAgentConfiguration(), createKeyEncoder(MAX_PARALLELISM));
        try {
            // Own key's key-group computed from the WAL key; the filter accepts only this
            // key-group.
            int ownedKeyGroup =
                    ActionStateUtil.parseKeyGroup(generateKey("A", 1L, testAction, testEvent, 128));
            recoveredStore.setOwnershipFilter(kg -> kg == ownedKeyGroup);
            recoveredStore.rebuildState(List.of(marker));

            // Owned key is recovered; foreign key is filtered out and never enters the cache.
            assertThat(recoveredStore.get("A", 1L, testAction, testEvent)).isNotNull();
            assertThat(recoveredStore.get("B", 1L, testAction, testEvent)).isNull();
        } finally {
            recoveredStore.close();
            // Prevent double-close in tearDown
            store = null;
        }
    }

    @Test
    void testPruneWorksAfterRecovery() throws Exception {
        // Capture recovery marker BEFORE writing data.
        Object marker = store.getRecoveryMarker();

        store.put(TEST_KEY, 1L, testAction, testEvent, new ActionState(testEvent));
        store.put(TEST_KEY, 2L, testAction, testEvent, new ActionState(testEvent));
        store.put(TEST_KEY, 3L, testAction, testEvent, new ActionState(testEvent));
        store.close();

        // Simulate recovery: new store instance
        FlussActionStateStore recoveredStore =
                new FlussActionStateStore(
                        createAgentConfiguration(), createKeyEncoder(MAX_PARALLELISM));
        try {
            // Rebuild state from the log using recovery markers
            recoveredStore.rebuildState(List.of(marker));

            assertThat(recoveredStore.get(TEST_KEY, 1L, testAction, testEvent)).isNotNull();
            assertThat(recoveredStore.get(TEST_KEY, 2L, testAction, testEvent)).isNotNull();
            assertThat(recoveredStore.get(TEST_KEY, 3L, testAction, testEvent)).isNotNull();

            recoveredStore.pruneState(TEST_KEY, 2L);

            // Check surviving entry first (get() divergence cleanup side-effect)
            assertThat(recoveredStore.get(TEST_KEY, 3L, testAction, testEvent)).isNotNull();
            assertThat(recoveredStore.get(TEST_KEY, 1L, testAction, testEvent)).isNull();
            assertThat(recoveredStore.get(TEST_KEY, 2L, testAction, testEvent)).isNull();
        } finally {
            recoveredStore.close();
        }
    }

    // ==================== Multi-bucket ====================

    @Test
    @SuppressWarnings("unchecked")
    void testMultiBucketRecovery() throws Exception {
        // Use a separate database/table with 4 buckets to test multi-bucket scenario
        String multiDb = "test_flink_agents_multi";
        String multiTable = "action_state_multi";
        AgentConfiguration multiConfig = createAgentConfiguration(multiDb, multiTable, 4);
        FlussActionStateStore multiStore =
                new FlussActionStateStore(multiConfig, createKeyEncoder(MAX_PARALLELISM));
        try {
            waitForTableReady(multiDb, multiTable);

            // Write states with different keys (likely distributed across buckets)
            Action action1 = new NoOpAction("multi-action");
            for (int i = 0; i < 10; i++) {
                String key = "multi-key-" + i;
                multiStore.put(key, 1L, action1, testEvent, new ActionState(testEvent));
            }

            // Verify all states are retrievable
            for (int i = 0; i < 10; i++) {
                String key = "multi-key-" + i;
                assertThat(multiStore.get(key, 1L, action1, testEvent)).isNotNull();
            }

            // Recovery marker should contain all 4 buckets
            Object marker = multiStore.getRecoveryMarker();
            assertThat(marker).isInstanceOf(Map.class);
            Map<Integer, Long> bucketOffsets = (Map<Integer, Long>) marker;
            assertThat(bucketOffsets).hasSize(4);

            // Write more data after marker
            for (int i = 10; i < 15; i++) {
                String key = "multi-key-" + i;
                multiStore.put(key, 1L, action1, testEvent, new ActionState(testEvent));
            }
            multiStore.close();

            // Recover into a new store instance
            FlussActionStateStore recoveredStore =
                    new FlussActionStateStore(multiConfig, createKeyEncoder(MAX_PARALLELISM));
            try {
                recoveredStore.rebuildState(List.of(marker));

                // Both refreshed pre-checkpoint states and later writes must be recovered.
                for (int i = 0; i < 15; i++) {
                    String key = "multi-key-" + i;
                    assertThat(recoveredStore.get(key, 1L, action1, testEvent)).isNotNull();
                }
            } finally {
                recoveredStore.close();
            }
        } finally {
            multiStore.close();
            // Prevent double-close in tearDown
            store = null;
        }
    }

    // ==================== Helpers ====================

    private AgentConfiguration createAgentConfiguration() {
        return createAgentConfiguration(TEST_DATABASE, TEST_TABLE, 1);
    }

    private AgentConfiguration createAgentConfiguration(
            String database, String table, int buckets) {
        AgentConfiguration config = new AgentConfiguration();
        config.set(FLUSS_BOOTSTRAP_SERVERS, FLUSS_CLUSTER.getBootstrapServers());
        config.set(FLUSS_DATABASE, database);
        config.set(FLUSS_TABLE, table);
        config.set(FLUSS_NUM_BUCKETS, buckets);
        return config;
    }

    private void waitForTableReady() throws Exception {
        waitForTableReady(TEST_DATABASE, TEST_TABLE);
    }

    private void waitForTableReady(String database, String table) throws Exception {
        TablePath tablePath = TablePath.of(database, table);
        try (org.apache.fluss.client.Connection conn =
                        org.apache.fluss.client.ConnectionFactory.createConnection(
                                FLUSS_CLUSTER.getClientConfig());
                Admin admin = conn.getAdmin()) {
            TableInfo tableInfo = admin.getTableInfo(tablePath).get();
            FLUSS_CLUSTER.waitUntilTableReady(tableInfo.getTableId());
        }
    }
}
