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
package org.apache.flink.agents.runtime.operator;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.decision.DecisionRequest;
import org.apache.flink.agents.api.decision.DecisionRequest.ChoiceQuestion;
import org.apache.flink.agents.api.decision.DecisionRequest.PredicateCriteria;
import org.apache.flink.agents.api.decision.DecisionRequest.PredicateQuestion;
import org.apache.flink.agents.api.decision.DecisionRequest.Question;
import org.apache.flink.agents.api.decision.DecisionRequest.ScoreQuestion;
import org.apache.flink.agents.api.decision.DecisionResult;
import org.apache.flink.agents.api.decision.DecisionResult.ChoiceAnswer;
import org.apache.flink.agents.api.decision.DecisionResult.PredicateAnswer;
import org.apache.flink.agents.api.decision.DecisionResult.ScoreAnswer;
import org.apache.flink.agents.api.event.DecisionRequestEvent;
import org.apache.flink.agents.api.event.DecisionResponseEvent;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.plan.actions.DecisionModelAction;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercises the operator's keyed task queue without an action state store. */
public class DecisionEventStateTest {
    @ParameterizedTest(name = "rocksDb={0}, withParams={1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void queuedDecisionRequestSurvivesPollAndRestore(boolean rocksDb, boolean withParams)
            throws Exception {
        var input = Map.of("items", List.of("invoice"));
        var predicate = Question.predicate(null, new PredicateCriteria(List.of("paid"), null));
        var choice = Question.choice(Map.of("review", List.of("manual")), Map.of("limit", 1));
        var score = Question.score(List.of("low", Map.of("label", "high")), null);
        Map<String, Question> questions = new LinkedHashMap<>();
        questions.put("ok", predicate);
        questions.put("route", choice);
        questions.put("risk", score);
        var request = new DecisionRequest(input, questions);
        var event = new DecisionRequestEvent("model", request);
        if (withParams) {
            event.withRequestParams(Map.of("options", List.of("strict")));
        }

        for (Event queued :
                pollAndRestore(rocksDb, DecisionModelAction.getDecisionModelAction(), event)) {
            var restored = (DecisionRequestEvent) queued;
            assertThatThrownBy(() -> restored.getRequestParams().put("x", 1))
                    .isInstanceOf(UnsupportedOperationException.class);
            if (withParams) {
                assertReadOnlyList(restored.getRequestParams().get("options"), "strict");
            } else {
                assertThat(restored.getRequestParams()).isEmpty();
            }

            var actual = restored.getRequest();
            assertThat(actual.getInput()).isEqualTo(input);
            assertReadOnlyList(((Map<?, ?>) actual.getInput()).get("items"), "invoice");
            assertThat(actual.getQuestions().keySet()).containsExactly("ok", "route", "risk");
            var ok = (PredicateQuestion) actual.getQuestions().get("ok");
            assertReadOnlyList(ok.getCriteria().getTrue(), "paid");
            assertThat(ok.getCriteria().getFalse()).isNull();
            var route = (ChoiceQuestion) actual.getQuestions().get("route");
            assertThat(route.getInstructions()).isEqualTo(Map.of("limit", 1));
            assertReadOnlyList(route.getCriteria().get("review"), "manual");
            var risk = (ScoreQuestion) actual.getQuestions().get("risk");
            assertThat(risk.getCriteria()).isEqualTo(List.of("low", Map.of("label", "high")));
            assertThatThrownBy(() -> ((Map<?, ?>) risk.getCriteria().get(1)).clear())
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @ParameterizedTest(name = "rocksDb={0}, withDetails={1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void queuedDecisionResponseSurvivesPollAndRestore(boolean rocksDb, boolean withDetails)
            throws Exception {
        var choice = new ChoiceAnswer("review", Map.of("review", 1.0), null);
        var score =
                new ScoreAnswer(
                        0,
                        Map.of(0, 1.0),
                        withDetails ? Map.of(0, List.of("low")) : Map.of(),
                        null);
        var result =
                new DecisionResult(
                        Map.of("ok", new PredicateAnswer(0.75), "route", choice, "risk", score),
                        "model",
                        null,
                        withDetails ? Map.of("source", "rule") : Map.of());
        var event = DecisionResponseEvent.success(UUID.randomUUID(), result);
        var handler =
                new Action(
                        "onResponse",
                        new JavaFunction(
                                DecisionEventStateTest.class,
                                "onResponse",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        List.of(DecisionResponseEvent.EVENT_TYPE));

        for (Event queued : pollAndRestore(rocksDb, handler, event)) {
            var restored = (DecisionResponseEvent) queued;
            assertThat(restored.getRequestId()).isEqualTo(event.getRequestId());
            var actual = restored.getResponse();
            var answers = actual.getAnswers();
            assertThatThrownBy(answers::clear).isInstanceOf(UnsupportedOperationException.class);
            assertThat(((PredicateAnswer) answers.get("ok")).getProbabilityTrue()).isEqualTo(0.75);
            assertThat(((ChoiceAnswer) answers.get("route")).getProbabilities())
                    .containsEntry("review", 1.0);
            var risk = (ScoreAnswer) answers.get("risk");
            assertThat(risk.getProbabilities()).containsEntry(0, 1.0);
            if (withDetails) {
                assertThat(actual.getMetadata()).containsEntry("source", "rule");
                assertReadOnlyList(risk.getLegend().get(0), "low");
            } else {
                assertThat(actual.getMetadata()).isEmpty();
                assertThat(risk.getLegend()).isEmpty();
            }
        }
    }

    public static void onResponse(Event event, RunnerContext context) {}

    private static void assertReadOnlyList(Object value, String expected) {
        assertThat(value).isEqualTo(List.of(expected));
        assertThatThrownBy(() -> ((List<?>) value).clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private static List<Event> pollAndRestore(boolean rocksDb, Action action, Event event)
            throws Exception {
        AgentPlan plan = new AgentPlan(Map.of(action.getName(), action));
        // Inspect restored tasks before the mailbox dispatches them.
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        OperatorSubtaskState snapshot;
        Event polled;
        try (var original = harness(plan, rocksDb)) {
            original.open();
            OperatorStateManager state = stateForKey(original);
            state.addActionTask(new JavaActionTask("k", event, action, 1L));
            snapshot = original.snapshot(1L, 1L);
            polled = state.pollNextActionTask().getEvent();
        }
        try (var restored = harness(plan, rocksDb)) {
            restored.initializeState(snapshot);
            restored.open();
            return List.of(polled, stateForKey(restored).pollNextActionTask().getEvent());
        }
    }

    private static OperatorStateManager stateForKey(
            KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness) {
        var operator = (ActionExecutionOperator<?, ?>) harness.getOperator();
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
