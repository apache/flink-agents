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
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingResult;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingTokenUsage;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQueryResult;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that {@link EmbeddingResult} and {@link VectorStoreQueryResult} values built from
 * unmodifiable or immutable lists remain readable after Flink keyed-state reads and checkpoint
 * recovery.
 */
class EmbeddingAndVectorResultStateTest {

    public static void handle(Event event, RunnerContext context) {}

    static Stream<Arguments> embeddingCases() {
        EmbeddingTokenUsage usage = new EmbeddingTokenUsage(12L, 12L);
        return Stream.of(
                        new EmbeddingResult<>(List.of(), null),
                        new EmbeddingResult<>(Collections.emptyList(), usage),
                        new EmbeddingResult<>(
                                List.of(new float[] {0.25f, -1.5f}, new float[] {2.0f, 3.5f}),
                                usage),
                        new EmbeddingResult<>(
                                Collections.unmodifiableList(List.of(new float[] {1.0f, 2.0f})),
                                null),
                        new EmbeddingResult<>(Arrays.asList(new float[] {3.0f, 4.0f}), null),
                        new EmbeddingResult<>(
                                new LinkedList<>(List.of(new float[] {5.0f, 6.0f})), usage),
                        new EmbeddingResult<>(new float[] {0.5f, 1.5f}, usage))
                .flatMap(
                        result ->
                                Stream.of(
                                        Arguments.of(false, false, result),
                                        Arguments.of(false, true, result),
                                        Arguments.of(true, false, result),
                                        Arguments.of(true, true, result)));
    }

    static Stream<Arguments> vectorQueryCases() {
        Document doc1 = new Document("first", Map.of("source", "wiki"), "doc-1", null, 0.95f);
        Document doc2 = new Document("second", Map.of(), "doc-2");
        return Stream.of(
                        new VectorStoreQueryResult(List.of()),
                        new VectorStoreQueryResult(Collections.emptyList()),
                        new VectorStoreQueryResult(List.of(doc1, doc2)),
                        new VectorStoreQueryResult(Collections.unmodifiableList(List.of(doc1))))
                .flatMap(
                        result ->
                                Stream.of(
                                        Arguments.of(false, false, result),
                                        Arguments.of(false, true, result),
                                        Arguments.of(true, false, result),
                                        Arguments.of(true, true, result)));
    }

    @ParameterizedTest(name = "rocksDb={0}, restore={1}, {2}")
    @MethodSource("embeddingCases")
    void queuedEmbeddingResultSurvivesState(
            boolean rocksDb, boolean restore, EmbeddingResult<?> expected) throws Exception {
        EmbeddingResult<?> actual =
                roundTripQueuedValue(rocksDb, restore, expected, EmbeddingResult.class);
        if (expected.getEmbeddings() instanceof List) {
            List<?> expectedVectors = (List<?>) expected.getEmbeddings();
            assertThat(actual.getEmbeddings()).isInstanceOf(expected.getEmbeddings().getClass());
            List<?> actualVectors = (List<?>) actual.getEmbeddings();
            assertThat(actualVectors).hasSameSizeAs(expectedVectors);
            for (int i = 0; i < expectedVectors.size(); i++) {
                assertThat((float[]) actualVectors.get(i))
                        .containsExactly((float[]) expectedVectors.get(i));
            }
        } else {
            assertThat((float[]) actual.getEmbeddings())
                    .containsExactly((float[]) expected.getEmbeddings());
        }
        if (expected.getTokenUsage() == null) {
            assertThat(actual.getTokenUsage()).isNull();
        } else {
            assertThat(actual.getTokenUsage()).isNotNull();
            assertThat(actual.getTokenUsage().getPromptTokens())
                    .isEqualTo(expected.getTokenUsage().getPromptTokens());
            assertThat(actual.getTokenUsage().getTotalTokens())
                    .isEqualTo(expected.getTokenUsage().getTotalTokens());
        }
    }

    @ParameterizedTest(name = "rocksDb={0}, restore={1}, {2}")
    @MethodSource("vectorQueryCases")
    void queuedVectorStoreQueryResultSurvivesState(
            boolean rocksDb, boolean restore, VectorStoreQueryResult expected) throws Exception {
        VectorStoreQueryResult actual =
                roundTripQueuedValue(rocksDb, restore, expected, VectorStoreQueryResult.class);
        assertThat(actual.getDocuments()).containsExactlyElementsOf(expected.getDocuments());
    }

    private static <T> T roundTripQueuedValue(
            boolean rocksDb, boolean restore, T expected, Class<T> valueType) throws Exception {
        Action action =
                new Action(
                        "handle",
                        new JavaFunction(
                                EmbeddingAndVectorResultStateTest.class,
                                "handle",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        List.of(InputEvent.EVENT_TYPE));
        AgentPlan plan = new AgentPlan(Map.of(action.getName(), action));
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);

        OperatorSubtaskState snapshot;
        try (var original = harness(plan, rocksDb)) {
            original.open();
            OperatorStateManager state = stateManager(original);
            state.addActionTask(new JavaActionTask("k", new InputEvent(expected), action, 1L));
            if (!restore) {
                return poll(state, valueType);
            }
            snapshot = original.snapshot(1L, 1L);
        }
        try (var recovered = harness(plan, rocksDb)) {
            recovered.initializeState(snapshot);
            recovered.open();
            return poll(stateManager(recovered), valueType);
        }
    }

    private static <T> T poll(OperatorStateManager state, Class<T> valueType) throws Exception {
        ActionTask task = state.pollNextActionTask();
        assertThat(task).isNotNull();
        Object input = InputEvent.fromEvent(task.getEvent()).getInput();
        assertThat(input).isInstanceOf(valueType);
        return valueType.cast(input);
    }

    private static OperatorStateManager stateManager(
            KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness) {
        var operator = (ActionExecutionOperator<String, Object>) harness.getOperator();
        operator.setCurrentKey("k");
        return operator.getOperatorStateManager();
    }

    private static KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness(
            AgentPlan plan, boolean rocksDb) throws Exception {
        var harness =
                new KeyedOneInputStreamOperatorTestHarness<String, String, Object>(
                        new ActionExecutionOperatorFactory<>(plan, true),
                        (KeySelector<String, String>) value -> value,
                        TypeInformation.of(String.class));
        harness.setStateBackend(
                rocksDb ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
        return harness;
    }
}
