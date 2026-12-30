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
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.fluss.client.Connection;
import org.apache.fluss.client.admin.Admin;
import org.apache.fluss.client.admin.ListOffsetsResult;
import org.apache.fluss.client.admin.OffsetSpec;
import org.apache.fluss.client.table.Table;
import org.apache.fluss.client.table.scanner.Scan;
import org.apache.fluss.client.table.scanner.ScanRecord;
import org.apache.fluss.client.table.scanner.log.LogScanner;
import org.apache.fluss.client.table.scanner.log.ScanRecords;
import org.apache.fluss.client.table.writer.AppendWriter;
import org.apache.fluss.metadata.TableBucket;
import org.apache.fluss.metadata.TableInfo;
import org.apache.fluss.record.ChangeType;
import org.apache.fluss.row.BinaryString;
import org.apache.fluss.row.GenericRow;
import org.apache.fluss.row.InternalRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.KEY_SERIALIZER;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.createKeyEncoder;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.generateKey;
import static org.apache.flink.agenticstreams.runtime.utils.TestEvents.occurrence;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for {@link FlussActionStateStore} store-level behavior. */
public class FlussActionStateStoreTest {

    private static final String TEST_KEY = "test-key";
    private static final int MAX_PARALLELISM = 128;

    private AppendWriter mockWriter;
    private FlussActionStateStore store;
    private Action testAction;
    private Event testEvent;
    private ActionState testActionState;
    private Map<String, ActionState> actionStates;
    private Admin mockAdmin;
    private Table mockTable;

    @BeforeEach
    void setUp() throws Exception {
        mockWriter = mock(AppendWriter.class);
        when(mockWriter.append(any(InternalRow.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        actionStates = new ActionStateCache();
        store = createStore(MAX_PARALLELISM);

        testAction = new NoOpAction("test-action");
        testEvent = occurrence(new InputEvent("test data"));
        testActionState = new ActionState(testEvent);
    }

    private FlussActionStateStore createStore(int maxParallelism) {
        Connection connection = mock(Connection.class);
        Table table = mock(Table.class);
        mockTable = table;
        TableInfo tableInfo = mock(TableInfo.class);
        mockAdmin = mock(Admin.class);
        when(connection.getAdmin()).thenReturn(mockAdmin);
        when(table.getTableInfo()).thenReturn(tableInfo);
        when(tableInfo.getNumBuckets()).thenReturn(1);
        when(mockAdmin.listOffsets(any(), any(), any(OffsetSpec.class)))
                .thenReturn(
                        new ListOffsetsResult(Map.of(0, CompletableFuture.completedFuture(10L))));
        return new FlussActionStateStore(
                actionStates, connection, table, mockWriter, createKeyEncoder(maxParallelism));
    }

    @AfterEach
    void clearInterruptStatus() {
        Thread.interrupted();
    }

    @Test
    void testCheckpointRefreshesLatestStatesAfterCapturingOffsets() throws Exception {
        store.put(TEST_KEY, 1L, testAction, testEvent, testActionState);
        testActionState.addCallResult(new CallResult("call", new byte[] {1, 2}));
        store.put(TEST_KEY, 1L, testAction, testEvent, testActionState);
        // A completed action may belong to an input whose other actions are still pending.
        ActionState completed = new ActionState(testEvent);
        completed.markCompleted();
        store.put("other", 1L, testAction, testEvent, completed);
        clearInvocations(mockAdmin, mockWriter);

        assertThat(store.getRecoveryMarker()).isEqualTo(Map.of(0, 10L));

        org.mockito.InOrder order = inOrder(mockAdmin, mockWriter);
        order.verify(mockAdmin).listOffsets(any(), any(), any(OffsetSpec.LatestSpec.class));
        ArgumentCaptor<InternalRow> rows = ArgumentCaptor.forClass(InternalRow.class);
        order.verify(mockWriter, times(2)).append(rows.capture());
        assertThat(rows.getAllValues())
                .anySatisfy(
                        row -> {
                            ActionState saved = ActionStateSerde.deserialize(row.getBytes(1));
                            assertThat(saved.isCompleted()).isFalse();
                            assertThat(saved.getCallResults()).hasSize(1);
                            assertThat(row.getString(2).toString())
                                    .isEqualTo(
                                            ActionStateUtil.generateBusinessKeyIdentity(
                                                    TEST_KEY, KEY_SERIALIZER));
                        });
        assertThat(rows.getAllValues())
                .anySatisfy(
                        row ->
                                assertThat(
                                                ActionStateSerde.deserialize(row.getBytes(1))
                                                        .isCompleted())
                                        .isTrue());
    }

    @Test
    void testCheckpointRefreshesOnlySequencesNeedingReplay() throws Exception {
        ActionState completed = new ActionState(testEvent);
        completed.markCompleted();
        store.put(TEST_KEY, 1L, testAction, testEvent, completed);
        store.put(TEST_KEY, 2L, testAction, testEvent, completed);
        // Completed actions in an unfinished input still need replay protection.
        store.put(TEST_KEY, 3L, testAction, testEvent, completed);
        Action pendingAction = new NoOpAction("pending");
        store.put(TEST_KEY, 3L, pendingAction, testEvent, testActionState);
        store.put("no-boundary", 1L, testAction, testEvent, completed);
        Map<String, ActionState> cachedBeforeCheckpoint = new HashMap<>(actionStates);
        clearInvocations(mockWriter);

        assertThat(store.getRecoveryMarker(Map.of(TEST_KEY, 2L))).isEqualTo(Map.of(0, 10L));

        ArgumentCaptor<InternalRow> rows = ArgumentCaptor.forClass(InternalRow.class);
        verify(mockWriter, times(3)).append(rows.capture());
        assertThat(rows.getAllValues())
                .extracting(row -> row.getString(0).toString())
                .containsExactlyInAnyOrder(
                        generateKey(TEST_KEY, 3L, testAction, testEvent, MAX_PARALLELISM),
                        generateKey(TEST_KEY, 3L, pendingAction, testEvent, MAX_PARALLELISM),
                        generateKey("no-boundary", 1L, testAction, testEvent, MAX_PARALLELISM));
        assertThat(actionStates).containsExactlyInAnyOrderEntriesOf(cachedBeforeCheckpoint);

        // Boundaries belong to one snapshot; a later unbounded marker must refresh every state.
        clearInvocations(mockWriter);
        store.getRecoveryMarker();
        verify(mockWriter, times(5)).append(any());
    }

    @Test
    void testCheckpointBoundariesSeparateTypedKeysWithSameStringForm() throws Exception {
        store = createStore(1);
        store.put(1L, 1L, testAction, testEvent, testActionState);
        store.put("1", 1L, testAction, testEvent, testActionState);
        clearInvocations(mockWriter);

        store.getRecoveryMarker(Map.of(1L, 1L));

        ArgumentCaptor<InternalRow> rows = ArgumentCaptor.forClass(InternalRow.class);
        verify(mockWriter).append(rows.capture());
        assertThat(rows.getValue().getString(0).toString())
                .isEqualTo(generateKey("1", 1L, testAction, testEvent, 1));
        assertThat(actionStates).hasSize(2);
    }

    @Test
    void testCheckpointDoesNotRefreshPrunedOrDivergedStates() throws Exception {
        store.put(TEST_KEY, 1L, testAction, testEvent, testActionState);
        store.put(TEST_KEY, 2L, testAction, testEvent, testActionState);
        store.put(TEST_KEY, 3L, testAction, testEvent, testActionState);
        store.pruneState(TEST_KEY, 1L);
        store.get(TEST_KEY, 2L, new NoOpAction("different"), testEvent);
        clearInvocations(mockWriter);

        store.getRecoveryMarker();
        ArgumentCaptor<InternalRow> rows = ArgumentCaptor.forClass(InternalRow.class);
        verify(mockWriter).append(rows.capture());
        assertThat(rows.getValue().getString(0).toString())
                .isEqualTo(generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM));
        store.pruneState(TEST_KEY, 2L);
        clearInvocations(mockWriter);
        store.getRecoveryMarker();
        verify(mockWriter, never()).append(any());
    }

    @Test
    void testFailedCheckpointRefreshRetainsCacheForRetry() throws Exception {
        store.put(TEST_KEY, 1L, testAction, testEvent, testActionState);
        store.put("other", 1L, testAction, testEvent, testActionState);
        when(mockWriter.append(any(InternalRow.class)))
                .thenReturn(CompletableFuture.completedFuture(null))
                .thenReturn(CompletableFuture.failedFuture(new IOException("append failed")));
        assertThatThrownBy(store::getRecoveryMarker)
                .hasMessageContaining("Failed to refresh")
                .hasRootCauseMessage("append failed");
        assertThat(actionStates).hasSize(2);

        when(mockWriter.append(any(InternalRow.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        clearInvocations(mockWriter);
        assertThat(store.getRecoveryMarker()).isEqualTo(Map.of(0, 10L));
        verify(mockWriter, times(2)).append(any());
    }

    @Test
    void testInterruptedRefreshRestoresInterruptFlag() throws Exception {
        store.put(TEST_KEY, 1L, testAction, testEvent, testActionState);
        CompletableFuture<org.apache.fluss.client.table.writer.AppendResult> write =
                mock(CompletableFuture.class);
        when(write.get()).thenThrow(new InterruptedException("cancelled"));
        when(mockWriter.append(any(InternalRow.class))).thenReturn(write);

        assertThatThrownBy(store::getRecoveryMarker).hasCauseInstanceOf(InterruptedException.class);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        assertThat(actionStates).hasSize(1);
    }

    @Test
    void testInterruptedOffsetLookupDoesNotRefresh() throws Exception {
        ListOffsetsResult offsets = mock(ListOffsetsResult.class);
        CompletableFuture<Map<Integer, Long>> future = mock(CompletableFuture.class);
        when(future.get()).thenThrow(new InterruptedException("cancelled"));
        when(offsets.all()).thenReturn(future);
        when(mockAdmin.listOffsets(any(), any(), any(OffsetSpec.class))).thenReturn(offsets);
        store.put(TEST_KEY, 1L, testAction, testEvent, testActionState);
        clearInvocations(mockWriter);

        assertThatThrownBy(store::getRecoveryMarker).hasCauseInstanceOf(InterruptedException.class);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        verify(mockWriter, never()).append(any());
    }

    @Test
    void testPutActionState() throws Exception {
        store.put(TEST_KEY, 1L, testAction, testEvent, testActionState);

        ArgumentCaptor<InternalRow> rowCaptor = ArgumentCaptor.forClass(InternalRow.class);
        verify(mockWriter).append(rowCaptor.capture());

        String stateKey = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        assertThat(actionStates).containsKey(stateKey);
        assertThat(actionStates.get(stateKey)).isEqualTo(testActionState);
        assertThat(rowCaptor.getValue().getString(2).toString())
                .isEqualTo(ActionStateUtil.generateBusinessKeyIdentity(TEST_KEY, KEY_SERIALIZER))
                .isNotEqualTo(TEST_KEY);
    }

    @Test
    void testPutUsesDistinctDistributionIdentitiesForTypedKeysWithSameStringForm()
            throws Exception {
        store.put(1L, 1L, testAction, testEvent, testActionState);
        store.put("1", 1L, testAction, testEvent, testActionState);

        ArgumentCaptor<InternalRow> rowCaptor = ArgumentCaptor.forClass(InternalRow.class);
        verify(mockWriter, times(2)).append(rowCaptor.capture());

        assertThat(rowCaptor.getAllValues())
                .extracting(row -> row.getString(2).toString())
                .doesNotHaveDuplicates();
    }

    @Test
    void testPutActionStateWriterFailure() throws Exception {
        when(mockWriter.append(any(InternalRow.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("connection lost")));

        FlussActionStateStore failStore =
                new FlussActionStateStore(
                        actionStates,
                        mock(Connection.class),
                        mock(Table.class),
                        mockWriter,
                        createKeyEncoder(MAX_PARALLELISM));

        assertThatThrownBy(
                        () -> failStore.put(TEST_KEY, 1L, testAction, testEvent, testActionState))
                .isInstanceOf(Exception.class);

        // Cache should NOT be updated on write failure
        String stateKey = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        assertThat(actionStates).doesNotContainKey(stateKey);
    }

    @Test
    void testGetTriggersDivergenceCleanup() throws Exception {
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        // diverge: same key+seqNum, different action
        actionStates.put(
                generateKey(TEST_KEY, 2L, new NoOpAction("test-2"), testEvent, MAX_PARALLELISM),
                testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 3L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        store.get(TEST_KEY, 2L, new NoOpAction("test-1"), testEvent);

        // Divergence detected at seqNum 2 → removeIf clears seqNum > 2
        assertThat(store.get(TEST_KEY, 1L, testAction, testEvent)).isNotNull();
        assertThat(store.get(TEST_KEY, 2L, testAction, testEvent)).isNotNull();
        assertThat(store.get(TEST_KEY, 3L, testAction, testEvent)).isNull();
    }

    /**
     * Regression test for cross-key pruning: a numeric business key must not match another record's
     * sequence-number segment. Here business key 1 at seqNum 5 collides, on substring matching,
     * with pruning business key 5 — segment-exact matching must keep it.
     */
    @Test
    void testPruneStateDoesNotCrossNumericKeyAndSeqNum() throws Exception {
        String keyOneAtSeqFive = generateKey(1L, 5L, testAction, testEvent, MAX_PARALLELISM);
        String keyFiveAtSeqThree = generateKey(5L, 3L, testAction, testEvent, MAX_PARALLELISM);
        actionStates.put(keyOneAtSeqFive, testActionState);
        actionStates.put(keyFiveAtSeqThree, testActionState);

        store.pruneState(5L, 10L);

        // Key 5's record (seqNum 3 <= 10) is pruned; key 1's record must survive even though its
        // seqNum segment ("_5_") textually contains the pruned business key.
        assertThat(actionStates).containsKey(keyOneAtSeqFive);
        assertThat(actionStates).doesNotContainKey(keyFiveAtSeqThree);
    }

    /**
     * The divergence cleanup inside {@code get()} must be scoped to the requested business key: a
     * cache miss for one key must not evict another key's newer states.
     */
    @Test
    void testGetCleanupIsScopedToRequestedKey() throws Exception {
        String otherKeyNewerState =
                generateKey("other-key", 9L, testAction, testEvent, MAX_PARALLELISM);
        actionStates.put(otherKeyNewerState, testActionState);

        // Cache miss for TEST_KEY at seqNum 1 triggers cleanup of states with seqNum > 1.
        assertThat(store.get(TEST_KEY, 1L, testAction, testEvent)).isNull();

        assertThat(actionStates).containsKey(otherKeyNewerState);
    }

    @Test
    void testGetCleanupSeparatesTypedKeysWithSameStringForm() throws Exception {
        FlussActionStateStore collisionStore = createStore(1);
        String stringKeyNewerState = generateKey("1", 9L, testAction, testEvent, 1);
        actionStates.put(stringKeyNewerState, testActionState);

        assertThat(collisionStore.get(1L, 1L, testAction, testEvent)).isNull();

        assertThat(actionStates).containsKey(stringKeyNewerState);
    }

    @Test
    void testPruneSeparatesTypedKeysWithSameStringForm() throws Exception {
        FlussActionStateStore collisionStore = createStore(1);
        String numericState = generateKey(1L, 1L, testAction, testEvent, 1);
        String stringState = generateKey("1", 1L, testAction, testEvent, 1);
        actionStates.put(numericState, testActionState);
        actionStates.put(stringState, testActionState);

        collisionStore.pruneState(1L, 1L);

        assertThat(actionStates).doesNotContainKey(numericState).containsKey(stringState);
    }

    // ==================== rebuildState tests ====================

    @Test
    void testRebuildStateSkipsOnEmptyMarkers() throws Exception {
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        store.rebuildState(Collections.emptyList());

        // Empty markers → rebuild is skipped, cache is NOT cleared
        assertThat(actionStates).isNotEmpty();
    }

    @Test
    void testRebuildStateRejectsNonMapMarker() throws Exception {
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        // A marker another backend wrote can't locate records in this table.
        assertThatThrownBy(() -> store.rebuildState(List.of("invalid-marker")))
                .isInstanceOf(ActionStateReuseException.class)
                .hasMessage("Unsupported Fluss action-state recovery marker: java.lang.String");
        assertThat(actionStates).isEmpty();
    }

    @Test
    void testRebuildStateRejectsChangedBucketSet() throws Exception {
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        assertThatThrownBy(() -> store.rebuildState(List.of(Map.of(1, 0L))))
                .isInstanceOf(ActionStateReuseException.class)
                .hasMessageContaining("Recovery marker bucket set [1] does not match");
        assertThat(actionStates).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {5L, 15L})
    void testRebuildStateRejectsMarkerOutsideRetainedOffsets(long markerOffset) throws Exception {
        Scan scan = mock(Scan.class);
        when(mockTable.newScan()).thenReturn(scan);
        when(scan.createLogScanner()).thenReturn(mock(LogScanner.class));

        // The table keeps offsets [10, 10]: offset 5 was deleted, and offset 15 is past the end
        // of a truncated or reset log.
        assertThatThrownBy(() -> store.rebuildState(List.of(Map.of(0, markerOffset))))
                .isInstanceOf(ActionStateReuseException.class)
                .hasMessage("Failed to rebuild state from Fluss log table")
                .rootCause()
                .hasMessageStartingWith("Data loss detected for bucket 0");
        assertThat(actionStates).isEmpty();
    }

    /** A record that can't be read discards the records replayed before it. */
    @Test
    void testRebuildStateDiscardsReplayedRecordsWhenARecordCannotBeRead() throws Exception {
        when(mockAdmin.listOffsets(any(), any(), any(OffsetSpec.EarliestSpec.class)))
                .thenReturn(
                        new ListOffsetsResult(Map.of(0, CompletableFuture.completedFuture(0L))));
        LogScanner scanner = mock(LogScanner.class);
        Scan scan = mock(Scan.class);
        when(mockTable.newScan()).thenReturn(scan);
        when(scan.createLogScanner()).thenReturn(scanner);
        String validKey = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        String unreadableKey = generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM);
        ScanRecord valid =
                new ScanRecord(
                        8L,
                        0L,
                        ChangeType.APPEND_ONLY,
                        GenericRow.of(
                                BinaryString.fromString(validKey),
                                ActionStateSerde.serialize(testActionState)));
        ScanRecord unreadable =
                new ScanRecord(
                        9L,
                        0L,
                        ChangeType.APPEND_ONLY,
                        GenericRow.of(
                                BinaryString.fromString(unreadableKey),
                                "not an action state".getBytes(StandardCharsets.UTF_8)));
        when(scanner.poll(any(Duration.class)))
                .thenReturn(
                        new ScanRecords(
                                Map.of(new TableBucket(1L, 0), List.of(valid, unreadable))));

        // The table keeps offsets [0, 10], so the replay reads offsets 8 and 9.
        assertThatThrownBy(() -> store.rebuildState(List.of(Map.of(0, 8L))))
                .isInstanceOf(ActionStateReuseException.class)
                .cause()
                .hasMessage("Cannot read the Fluss action-state record in bucket 0 at offset 9");
        assertThat(actionStates).isEmpty();
    }

    /** An offset lookup failure doesn't show whether the records are usable. */
    @Test
    void testRebuildStateDoesNotReportOffsetLookupFailureAsReuseFailure() {
        when(mockAdmin.listOffsets(any(), any(), any(OffsetSpec.class)))
                .thenReturn(
                        new ListOffsetsResult(
                                Map.of(
                                        0,
                                        CompletableFuture.failedFuture(
                                                new IOException("offset lookup timed out")))));

        assertThatThrownBy(() -> store.rebuildState(List.of(Map.of(0, 5L))))
                .isNotInstanceOf(ActionStateReuseException.class)
                .hasRootCauseMessage("offset lookup timed out");
    }

    @Test
    void testRebuildStateSkipsOnEmptyBucketOffsets() throws Exception {
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        // Empty map marker → no valid bucket offsets.
        // Same as above: cache is cleared before the early-return check.
        store.rebuildState(List.of(Map.of()));

        assertThat(actionStates).isEmpty();
    }

    /** Contract: both the table and the connection are closed when neither close fails. */
    @Test
    void testCloseClosesResources() throws Exception {
        Table mockTable = mock(Table.class);
        Connection mockConnection = mock(Connection.class);

        FlussActionStateStore closeableStore =
                new FlussActionStateStore(
                        actionStates,
                        mockConnection,
                        mockTable,
                        mockWriter,
                        createKeyEncoder(MAX_PARALLELISM));

        closeableStore.close();

        verify(mockTable).close();
        verify(mockConnection).close();
    }

    /**
     * Contract: a recorded table-close failure survives a clean connection close — the table's
     * exception still reaches the caller, and the connection is closed.
     */
    @Test
    void testCloseClosesConnectionWhenTableCloseFails() throws Exception {
        Table failingTable = mock(Table.class);
        Connection mockConnection = mock(Connection.class);
        RuntimeException tableFailure = new RuntimeException("table close failed");
        doThrow(tableFailure).when(failingTable).close();

        FlussActionStateStore closeableStore =
                new FlussActionStateStore(
                        actionStates,
                        mockConnection,
                        failingTable,
                        mockWriter,
                        createKeyEncoder(MAX_PARALLELISM));

        assertThat(catchThrowable(closeableStore::close)).isSameAs(tableFailure);

        verify(mockConnection).close();
    }

    /**
     * Contract: when both closes fail, the table's exception is the one thrown and the connection's
     * is attached to it as a suppressed exception, so neither failure is lost.
     */
    @Test
    void testCloseKeepsTableFailureWhenBothCloseFail() throws Exception {
        Table failingTable = mock(Table.class);
        Connection failingConnection = mock(Connection.class);
        IOException tableFailure = new IOException("table close failed");
        IOException connectionFailure = new IOException("connection close failed");
        doThrow(tableFailure).when(failingTable).close();
        doThrow(connectionFailure).when(failingConnection).close();

        FlussActionStateStore closeableStore =
                new FlussActionStateStore(
                        actionStates,
                        failingConnection,
                        failingTable,
                        mockWriter,
                        createKeyEncoder(MAX_PARALLELISM));

        Throwable thrown = catchThrowable(closeableStore::close);

        assertThat(thrown).isSameAs(tableFailure);
        assertThat(thrown.getSuppressed()).containsExactly(connectionFailure);
    }

    /**
     * Contract: when only the connection close fails, its exception reaches the caller unchanged,
     * with nothing attached as suppressed.
     */
    @Test
    void testCloseThrowsConnectionFailureWhenOnlyConnectionCloseFails() throws Exception {
        Table mockTable = mock(Table.class);
        Connection failingConnection = mock(Connection.class);
        RuntimeException connectionFailure = new RuntimeException("connection close failed");
        doThrow(connectionFailure).when(failingConnection).close();

        FlussActionStateStore closeableStore =
                new FlussActionStateStore(
                        actionStates,
                        failingConnection,
                        mockTable,
                        mockWriter,
                        createKeyEncoder(MAX_PARALLELISM));

        Throwable thrown = catchThrowable(closeableStore::close);

        assertThat(thrown).isSameAs(connectionFailure);
        assertThat(thrown.getSuppressed()).isEmpty();
    }

    /**
     * Contract: when closing the table throws a non-{@code Exception} {@code Throwable} and the
     * connection close then fails too, the throwable stays the failure the caller sees, the
     * connection is still closed, and the connection's failure is attached as suppressed.
     */
    @Test
    void testCloseKeepsTableErrorWhenConnectionCloseAlsoFails() throws Exception {
        Table failingTable = mock(Table.class);
        Connection failingConnection = mock(Connection.class);
        NoClassDefFoundError tableFailure = new NoClassDefFoundError("simulated teardown failure");
        RuntimeException connectionFailure = new RuntimeException("connection close failed");
        doThrow(tableFailure).when(failingTable).close();
        doThrow(connectionFailure).when(failingConnection).close();

        FlussActionStateStore closeableStore =
                new FlussActionStateStore(
                        actionStates,
                        failingConnection,
                        failingTable,
                        mockWriter,
                        createKeyEncoder(MAX_PARALLELISM));

        Throwable thrown = catchThrowable(closeableStore::close);

        assertThat(thrown).isSameAs(tableFailure);
        assertThat(thrown.getSuppressed()).containsExactly(connectionFailure);
        verify(failingConnection).close();
    }

    /**
     * Contract: when the table close fails and the connection close then throws a non-{@code
     * Exception} {@code Throwable}, the table's exception stays the failure the caller sees and the
     * connection's throwable is attached as suppressed.
     */
    @Test
    void testCloseKeepsTableFailureWhenConnectionCloseThrowsError() throws Exception {
        Table failingTable = mock(Table.class);
        Connection failingConnection = mock(Connection.class);
        IOException tableFailure = new IOException("table close failed");
        NoClassDefFoundError connectionFailure =
                new NoClassDefFoundError("simulated teardown failure");
        doThrow(tableFailure).when(failingTable).close();
        doThrow(connectionFailure).when(failingConnection).close();

        FlussActionStateStore closeableStore =
                new FlussActionStateStore(
                        actionStates,
                        failingConnection,
                        failingTable,
                        mockWriter,
                        createKeyEncoder(MAX_PARALLELISM));

        Throwable thrown = catchThrowable(closeableStore::close);

        assertThat(thrown).isSameAs(tableFailure);
        assertThat(thrown.getSuppressed()).containsExactly(connectionFailure);
    }
}
