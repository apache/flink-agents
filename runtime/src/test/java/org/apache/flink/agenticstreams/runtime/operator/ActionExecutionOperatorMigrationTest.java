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
package org.apache.flink.agenticstreams.runtime.operator;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.migration.FlinkAgentsVersion;
import org.apache.flink.agenticstreams.runtime.migration.SnapshotsGenerator;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.apache.flink.streaming.util.OperatorSnapshotUtil;
import org.apache.flink.util.StateMigrationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Checks how {@link ActionExecutionOperator} handles snapshots from earlier Flink Agents releases.
 *
 * <p>The snapshots live in {@code src/test/resources} and are written by the {@link
 * SnapshotsGenerator} methods on the release branch of each version. The test agent's actions and
 * the generated input must stay the same across releases, so a restore failure points at a state or
 * serializer change rather than a change in this test.
 */
class ActionExecutionOperatorMigrationTest {

    static Collection<FlinkAgentsVersion> versions() {
        return FlinkAgentsVersion.publishedVersions();
    }

    /**
     * Snapshot taken after every input finished, so no action or input is pending. Inputs are keyed
     * by parity: key 1 has seen 1 and 3, key 0 has seen 2.
     */
    @SnapshotsGenerator
    void writeAtRestSnapshot(FlinkAgentsVersion version) throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness = harness()) {
            harness.open();
            processAndWait(harness, 1L);
            processAndWait(harness, 3L);
            processAndWait(harness, 2L);
            assertThat(outputValues(harness)).containsExactly(1L, 4L, 2L);

            OperatorSnapshotUtil.writeStateHandle(
                    harness.snapshot(0L, 0L), "src/test/resources/" + atRestSnapshot(version));
        }
    }

    @Test
    void rejectsPreRenameSnapshotWithLegacyKeyedStateClasses() throws Exception {
        String snapshot =
                OperatorSnapshotUtil.getResourceFilename(atRestSnapshot(FlinkAgentsVersion.v0_4));
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness = harness()) {
            assertThatThrownBy(() -> harness.initializeState(snapshot))
                    .rootCause()
                    .isInstanceOf(ClassNotFoundException.class)
                    .hasMessageStartingWith("org.apache.flink.agents.");
        }
    }

    @ParameterizedTest(name = "Migration snapshot: {0}")
    @MethodSource("versions")
    void rejectsSnapshotWithLegacyProcessingKeySerializer(FlinkAgentsVersion version)
            throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness = harness()) {
            // Restore operator state separately so legacy keyed-state class names do not mask
            // the processing-key serializer check.
            OperatorSubtaskState snapshot =
                    OperatorSnapshotUtil.readStateHandle(
                            OperatorSnapshotUtil.getResourceFilename(atRestSnapshot(version)));
            harness.initializeState(
                    OperatorSubtaskState.builder()
                            .setManagedOperatorState(snapshot.getManagedOperatorState())
                            .build());

            // The snapshot records the processing-key serializer even when the list is empty.
            assertThatThrownBy(harness::open)
                    .isInstanceOf(StateMigrationException.class)
                    .hasMessageContaining("state typeSerializer for operator state");
        }
    }

    private static String atRestSnapshot(FlinkAgentsVersion version) {
        return "action-execution-operator-migration-at-rest-flink-agents" + version + "-snapshot";
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness()
            throws Exception {
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new ActionExecutionOperatorFactory(MigrationTestAgent.agentPlan(), true),
                (KeySelector<Long, Long>) value -> value % 2,
                TypeInformation.of(Long.class));
    }

    private static void processAndWait(
            KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness, long input)
            throws Exception {
        harness.processElement(new StreamRecord<>(input));
        ((ActionExecutionOperator<Long, Object>) harness.getOperator())
                .waitInFlightEventsFinished();
    }

    private static List<Object> outputValues(
            KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness) {
        List<Object> values = new ArrayList<>();
        for (Object record : harness.extractOutputStreamRecords()) {
            values.add(((StreamRecord<?>) record).getValue());
        }
        harness.getOutput().clear();
        return values;
    }

    /** Agent with one action that keeps a running total per key in short-term memory. */
    public static class MigrationTestAgent {

        private static final String TOTAL = "total";

        static AgentPlan agentPlan() throws Exception {
            Action accumulate =
                    new Action(
                            "accumulate",
                            new JavaFunction(
                                    MigrationTestAgent.class,
                                    "accumulate",
                                    new Class<?>[] {Event.class, RunnerContext.class}),
                            List.of(InputEvent.EVENT_TYPE));
            return new AgentPlan(Map.of(accumulate.getName(), accumulate));
        }

        public static void accumulate(Event event, RunnerContext context) throws Exception {
            long input = (Long) InputEvent.fromEvent(event).getInput();
            MemoryObject memory = context.getShortTermMemory();
            long total = memory.isExist(TOTAL) ? (Long) memory.get(TOTAL).getValue() : 0L;
            memory.set(TOTAL, total + input);
            context.sendEvent(new OutputEvent(total + input));
        }
    }
}
