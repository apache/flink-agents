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
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.rerank.RerankHit;
import org.apache.flink.agenticstreams.api.rerank.RerankResult;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Verifies that queued reranking results are readable after keyed-state recovery. */
class RerankResultStateTest {

    public static void handle(Event event, RunnerContext context) {}

    static Stream<Arguments> cases() {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("tokens", 42);
        usage.put("cached_tokens", null);
        RerankResult populated =
                new RerankResult(
                        List.of(
                                new RerankHit(0, 0.9, TextBlock.of("first")),
                                new RerankHit(1, 0.3, null)),
                        usage,
                        "request");
        return Stream.of(
                        new RerankResult(List.of(), null, null),
                        new RerankResult(List.of(), Map.of(), "empty"),
                        populated)
                .flatMap(
                        result ->
                                Stream.of(
                                        Arguments.of(false, false, result),
                                        Arguments.of(false, true, result),
                                        Arguments.of(true, false, result),
                                        Arguments.of(true, true, result)));
    }

    @ParameterizedTest(name = "rocksDb={0}, restore={1}, {2}")
    @MethodSource("cases")
    void queuedRerankResultSurvivesState(boolean rocksDb, boolean restore, RerankResult expected)
            throws Exception {
        Action action =
                new Action(
                        "handle",
                        new JavaFunction(
                                RerankResultStateTest.class,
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
                assertResult(expected, poll(state));
                return;
            }
            snapshot = original.snapshot(1L, 1L);
        }
        try (var recovered = harness(plan, rocksDb)) {
            recovered.initializeState(snapshot);
            recovered.open();
            assertResult(expected, poll(stateManager(recovered)));
        }
    }

    private static RerankResult poll(OperatorStateManager state) throws Exception {
        ActionTask task = state.pollNextActionTask();
        assertThat(task).isNotNull();
        Object input = InputEvent.fromEvent(task.getEvent()).getInput();
        assertThat(input).isInstanceOf(RerankResult.class);
        return (RerankResult) input;
    }

    private static void assertResult(RerankResult expected, RerankResult actual) {
        assertThat(actual.getResults()).containsExactlyElementsOf(expected.getResults());
        assertThat(actual.getUsage()).containsExactlyEntriesOf(expected.getUsage());
        assertThat(actual.getRequestId()).isEqualTo(expected.getRequestId());
        assertThatThrownBy(() -> actual.getResults().add(new RerankHit(2, 0.1, null)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> actual.getUsage().put("extra", 1))
                .isInstanceOf(UnsupportedOperationException.class);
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
