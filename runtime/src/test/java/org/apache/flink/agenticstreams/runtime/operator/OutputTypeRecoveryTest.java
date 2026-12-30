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
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.agents.ReActAgent;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agenticstreams.runtime.actionstate.InMemoryActionStateStore;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Checks that a completed action's typed output keeps its declared type when it is replayed. */
class OutputTypeRecoveryTest {

    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicBoolean FAIL_STOP = new AtomicBoolean();
    private static Supplier<Event> emitted;
    private static Object structuredOutput;

    /** Simple output POJO. */
    public static class Review {
        public String id;
        public int score;

        public Review() {}

        public Review(String id, int score) {
            this.id = id;
            this.score = score;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Review
                    && Objects.equals(id, ((Review) o).id)
                    && score == ((Review) o).score;
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, score);
        }
    }

    /** Emits the configured event once per input. */
    public static class EmittingAgent {
        public static void emit(Event event, RunnerContext ctx) {
            CALLS.incrementAndGet();
            ctx.sendEvent(emitted.get());
        }

        public static void emitAfterAsyncCall(Event event, RunnerContext ctx) throws Exception {
            CALLS.incrementAndGet();
            Long output =
                    ctx.durableExecuteAsync(
                                    new DurableCallable<Long>() {
                                        @Override
                                        public String getId() {
                                            return "output";
                                        }

                                        @Override
                                        public Class<Long> getResultClass() {
                                            return Long.class;
                                        }

                                        @Override
                                        public Long call() {
                                            return 7L;
                                        }
                                    })
                            .await();
            ctx.sendEvent(new OutputEvent(output));
        }

        public static void respond(Event event, RunnerContext ctx) {
            CALLS.incrementAndGet();
            ctx.sendEvent(
                    ChatResponseEvent.success(
                                    UUID.randomUUID(), new ChatResult(ChatMessage.assistant("ok")))
                            .withStructuredOutput(structuredOutput));
        }

        /** Fails once, so the chat response is saved but the final output is not. */
        public static void failOnceThenStop(Event event, RunnerContext ctx) {
            if (FAIL_STOP.getAndSet(false)) {
                throw new IllegalStateException("failed before stopAction");
            }
            ReActAgent.stopAction(event, ctx);
        }
    }

    static Stream<Arguments> outputs() {
        return Stream.of(
                Arguments.of(Types.STRING, "ok"),
                Arguments.of(Types.LONG, 7L),
                Arguments.of(Types.LONG, 1L << 40),
                Arguments.of(TypeInformation.of(Review.class), new Review("a", 5)),
                Arguments.of(Types.ROW(Types.LONG, Types.STRING), Row.of(7L, "x")),
                Arguments.of(Types.LIST(Types.LONG), new LinkedList<>(List.of(7L, 8L))));
    }

    @ParameterizedTest
    @MethodSource("outputs")
    void replayedOutputKeepsDeclaredType(TypeInformation<?> type, Object value) throws Exception {
        assertThat(replay(type, () -> new OutputEvent(value))).containsExactly(value);
    }

    @Test
    void replayedOutputSentAsBaseEventKeepsDeclaredType() throws Exception {
        assertThat(
                        replay(
                                Types.LONG,
                                () -> new Event(OutputEvent.EVENT_TYPE, Map.of("output", 7L))))
                .containsExactly(7L);
    }

    @ParameterizedTest(name = "parallel execution enabled: {0}")
    @ValueSource(booleans = {true, false})
    void replayedOutputOfAsyncActionKeepsDeclaredType(boolean parallel) throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        assertThat(replay(Types.LONG, config, action("emitAfterAsyncCall", InputEvent.EVENT_TYPE)))
                .containsExactly(7L);
    }

    @ParameterizedTest
    @MethodSource("outputs")
    void replayedStructuredOutputKeepsDeclaredType(TypeInformation<?> type, Object value)
            throws Exception {
        structuredOutput = value;
        FAIL_STOP.set(true);
        Action respond = action("respond", InputEvent.EVENT_TYPE);
        Action stop = action("failOnceThenStop", ChatResponseEvent.EVENT_TYPE);
        assertThat(replay(type, new AgentConfiguration(), respond, stop)).containsExactly(value);
    }

    private static List<Object> replay(TypeInformation<?> type, Supplier<Event> event)
            throws Exception {
        emitted = event;
        return replay(type, new AgentConfiguration(), action("emit", InputEvent.EVENT_TYPE));
    }

    /**
     * Runs the action, restores the checkpoint taken before it, and returns the replayed output.
     */
    private static List<Object> replay(
            TypeInformation<?> type, AgentConfiguration config, Action... actions)
            throws Exception {
        CALLS.set(0);
        InMemoryActionStateStore store = new InMemoryActionStateStore(false);
        OperatorSubtaskState snapshot;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness =
                harness(store, type, config, actions)) {
            harness.open();
            snapshot = harness.snapshot(1L, 1L);
            if (FAIL_STOP.get()) {
                assertThatThrownBy(() -> process(harness))
                        .hasRootCauseMessage("failed before stopAction");
            } else {
                process(harness);
            }
        }

        // The Kafka and Fluss stores hand recovery a deserialized copy, not the live object.
        store.getKeyedActionStates()
                .values()
                .forEach(
                        states ->
                                states.replaceAll(
                                        (key, state) ->
                                                ActionStateSerde.deserialize(
                                                        ActionStateSerde.serialize(state))));

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness =
                harness(store, type, config, actions)) {
            harness.initializeState(snapshot);
            harness.open();
            process(harness);
            assertThat(CALLS).as("the completed action is replayed, not rerun").hasValue(1);
            return harness.extractOutputValues();
        }
    }

    private static Action action(String method, String eventType) throws Exception {
        return new Action(
                method,
                new JavaFunction(
                        EmittingAgent.class,
                        method,
                        new Class<?>[] {Event.class, RunnerContext.class}),
                List.of(eventType));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness(
            InMemoryActionStateStore store,
            TypeInformation<?> type,
            AgentConfiguration config,
            Action... actions)
            throws Exception {
        Map<String, Action> actionsByName = new HashMap<>();
        for (Action action : actions) {
            actionsByName.put(action.getName(), action);
        }
        AgentPlan plan = new AgentPlan(actionsByName, new HashMap<>(), config);
        ActionExecutionOperatorFactory factory =
                new ActionExecutionOperatorFactory<>(plan, true, store);
        factory.setOutputType(type, new ExecutionConfig());
        return new KeyedOneInputStreamOperatorTestHarness<>(
                factory, (KeySelector<Long, Long>) value -> 0L, TypeInformation.of(Long.class));
    }

    private static void process(KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness)
            throws Exception {
        harness.processElement(new StreamRecord<>(1L));
        ((ActionExecutionOperator<?, ?>) harness.getOperator()).waitInFlightEventsFinished();
    }
}
