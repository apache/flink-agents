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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecoveryMarkerStateTest {

    @Test
    void restoresExplicitMarkersWithGenericTypesDisabled() throws Exception {
        List<Object> markers =
                List.of(
                        new KafkaActionStateRecoveryMarker(
                                "topic", "topic-id", Map.of(0, 4L, 1, 8L)),
                        Map.of(1, 21L));
        OperatorSubtaskState checkpoint;
        try (var harness = newHarnessWithGenericTypesDisabled()) {
            harness.open();
            markerState(harness, RecoveryMarkerState.descriptor()).update(markers);
            checkpoint = harness.snapshot(1, 1);
        }

        try (var harness = newHarnessWithGenericTypesDisabled()) {
            harness.initializeState(checkpoint);
            harness.open();
            assertThat(markerState(harness, RecoveryMarkerState.descriptor()).get())
                    .containsExactlyElementsOf(markers);
        }
    }

    @Test
    void rejectsLegacyKryoMarkerState() throws Exception {
        OperatorSubtaskState checkpoint;
        try (var harness =
                new AbstractStreamOperatorTestHarness<>(
                        new AbstractStreamOperator<>() {}, 1, 1, 0)) {
            harness.open();
            markerState(
                            harness,
                            new ListStateDescriptor<>(
                                    RecoveryMarkerState.NAME, TypeInformation.of(Object.class)))
                    .add(new KafkaActionStateRecoveryMarker("topic", "topic-id", Map.of(0, 4L)));
            checkpoint = harness.snapshot(1, 1);
        }

        try (var harness = newHarnessWithGenericTypesDisabled()) {
            harness.initializeState(checkpoint);
            harness.open();
            assertThatThrownBy(() -> markerState(harness, RecoveryMarkerState.descriptor()))
                    .isInstanceOf(StateMigrationException.class);
        }
    }

    private AbstractStreamOperatorTestHarness<Object> newHarnessWithGenericTypesDisabled()
            throws Exception {
        var harness =
                new AbstractStreamOperatorTestHarness<>(new AbstractStreamOperator<>() {}, 1, 1, 0);
        harness.getExecutionConfig()
                .configure(
                        new Configuration().set(PipelineOptions.GENERIC_TYPES, false),
                        getClass().getClassLoader());
        return harness;
    }

    private static ListState<Object> markerState(
            AbstractStreamOperatorTestHarness<?> harness, ListStateDescriptor<Object> descriptor)
            throws Exception {
        return ((AbstractStreamOperator<?>) harness.getOperator())
                .getOperatorStateBackend()
                .getUnionListState(descriptor);
    }
}
