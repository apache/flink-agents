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
package org.apache.flink.agents.runtime.actionstate;

import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ListStateDescriptor;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.PipelineOptions;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.util.AbstractStreamOperatorTestHarness;
import org.apache.flink.util.StateMigrationException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecoveryMarkerStateTest {

    @Test
    void restoresLegacyMarkersAndWritesThemWithTheExplicitSerializer() throws Exception {
        List<Object> markers =
                List.of(
                        new KafkaActionStateRecoveryMarker(
                                "topic", "topic-id", Map.of(0, 4L, 1, 8L)),
                        new HashMap<>(Map.of(1, 21L)));
        OperatorSubtaskState legacyCheckpoint;
        try (var harness =
                new AbstractStreamOperatorTestHarness<>(
                        new AbstractStreamOperator<>() {}, 1, 1, 0)) {
            harness.open();
            markerState(
                            harness,
                            new ListStateDescriptor<>(
                                    RecoveryMarkerState.NAME, TypeInformation.of(Object.class)))
                    .update(markers);
            legacyCheckpoint = harness.snapshot(1, 1);
        }

        OperatorSubtaskState migratedCheckpoint;
        try (var harness =
                new AbstractStreamOperatorTestHarness<>(
                        new AbstractStreamOperator<>() {}, 1, 1, 0)) {
            harness.initializeState(legacyCheckpoint);
            harness.open();
            assertThat(markerState(harness, RecoveryMarkerState.descriptor()).get())
                    .containsExactlyElementsOf(markers);
            migratedCheckpoint = harness.snapshot(2, 2);
        }

        try (var harness =
                new AbstractStreamOperatorTestHarness<>(
                        new AbstractStreamOperator<>() {}, 1, 1, 0)) {
            harness.getExecutionConfig()
                    .configure(
                            new Configuration().set(PipelineOptions.GENERIC_TYPES, false),
                            getClass().getClassLoader());
            harness.initializeState(migratedCheckpoint);
            harness.open();
            assertThat(markerState(harness, RecoveryMarkerState.descriptor()).get())
                    .containsExactlyElementsOf(markers);
        }

        try (var harness =
                new AbstractStreamOperatorTestHarness<>(
                        new AbstractStreamOperator<>() {}, 1, 1, 0)) {
            harness.initializeState(migratedCheckpoint);
            harness.open();
            assertThatThrownBy(
                            () ->
                                    markerState(
                                            harness,
                                            new ListStateDescriptor<>(
                                                    RecoveryMarkerState.NAME,
                                                    TypeInformation.of(Object.class))))
                    .isInstanceOf(StateMigrationException.class);
        }
    }

    private static ListState<Object> markerState(
            AbstractStreamOperatorTestHarness<?> harness, ListStateDescriptor<Object> descriptor)
            throws Exception {
        return ((AbstractStreamOperator<?>) harness.getOperator())
                .getOperatorStateBackend()
                .getUnionListState(descriptor);
    }
}
