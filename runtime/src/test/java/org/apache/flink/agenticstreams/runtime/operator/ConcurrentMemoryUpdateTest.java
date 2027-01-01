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
import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.context.MemoryUpdate;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateUtil;
import org.apache.flink.agenticstreams.runtime.actionstate.InMemoryActionStateStore;
import org.apache.flink.agenticstreams.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl;
import org.apache.flink.agenticstreams.runtime.utils.RuntimeIdentity;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.common.typeutils.base.LongSerializer;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * In the concurrent write tests, the first Action waits for the second to access Memory. With
 * workers, the mailbox commits root Actions in dispatch order. With continuations, the second
 * Action can commit before the first resumes.
 */
@Timeout(30)
public class ConcurrentMemoryUpdateTest {
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static CountDownLatch secondAccess;

    private static void awaitSecond(RunnerContext ctx) throws Exception {
        ctx.executeAsync(
                        () -> {
                            if (!secondAccess.await(10, TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "Second Action did not access Memory");
                            }
                            return null;
                        })
                .await();
    }

    public static void seed(Event event, RunnerContext ctx) throws Exception {
        ctx.getSensoryMemory().set("user.seed", 1);
        ctx.sendEvent(new Event("ready"));
    }

    public static void writer(Event event, RunnerContext ctx) throws Exception {
        MemoryObject memory = ctx.getSensoryMemory();
        memory.set("user.pending", 2);
        assertThat(memory.get("user.pending").getValue()).isEqualTo(2);
        awaitSecond(ctx);
        // Direct lookup and enumeration must agree on siblings committed during the wait.
        boolean visible = memory.isExist("user.right");
        assertThat(memory.get("user").getFieldNames().contains("right")).isEqualTo(visible);
        assertThat(memory.get("user").getFields().containsKey("right")).isEqualTo(visible);
    }

    public static void reader(Event event, RunnerContext ctx) throws Exception {
        try {
            MemoryObject memory = ctx.getSensoryMemory();
            assertThat(memory.isExist("user.pending")).isFalse();
            ctx.sendEvent(new OutputEvent(memory.get("user").getFieldNames()));
            memory.set("user.right", 3);
        } finally {
            secondAccess.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncommittedFieldsArePrivate(boolean rocksDb) throws Exception {
        // Both Actions start with the same committed parent.
        try (var h =
                harness(
                        rocksDb,
                        true,
                        null,
                        input("seed"),
                        action("writer", "ready"),
                        action("reader", "ready"))) {
            h.open();
            process(h, "seed");
            assertThat(h.extractOutputValues()).containsExactly(List.of("seed"));
        }
    }

    public static void first(Event event, RunnerContext ctx) throws Exception {
        CALLS.incrementAndGet();
        MemoryObject memory = ctx.getShortTermMemory();
        memory.set((String) InputEvent.fromEvent(event).getInput(), 1);
        memory.set("counter", 1);
        ctx.getSensoryMemory().set("counter", 1);
        awaitSecond(ctx);
        ctx.sendEvent(new OutputEvent(1));
    }

    public static void readOnly(Event event, RunnerContext ctx) throws Exception {
        assertThat(ctx.getShortTermMemory().get("missing")).isNull();
        secondAccess.countDown();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void readOnlyActionCannotReplaceTheRoot(boolean rocksDb) throws Exception {
        try (var h = harness(rocksDb, true, null, input("first"), input("readOnly"))) {
            h.open();
            process(h, "name");
            assertThat(shortTermMemory(h).getFields())
                    .containsExactlyInAnyOrderEntriesOf(Map.of("name", 1, "counter", 1));
        }
    }

    public static void sibling(Event event, RunnerContext ctx) throws Exception {
        CALLS.incrementAndGet();
        MemoryObject memory = ctx.getShortTermMemory();
        memory.set("user.right", 2);
        memory.set("counter", 2);
        ctx.sendEvent(new OutputEvent(2));
        secondAccess.countDown();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void commitAndReplayPreserveSiblingsAndTheLastValue(boolean rocksDb) throws Exception {
        var journal = new InMemoryActionStateStore(false);
        CALLS.set(0);
        Action first = input("first");
        Action second = input("sibling");
        OperatorSubtaskState snapshot;
        try (var h = harness(rocksDb, true, journal, first, second)) {
            h.open();
            snapshot = h.snapshot(1L, 1L);
            process(h, "user.left");
            assertCommitted(h);
        }
        // The checkpoint precedes the writes. The journal contains both completed Actions.
        try {
            var records = journal.getKeyedActionStates().get(0L);
            records.replaceAll(
                    (key, value) ->
                            ActionStateSerde.deserialize(ActionStateSerde.serialize(value)));
            for (boolean parallel : List.of(true, false)) {
                try (var h = harness(rocksDb, parallel, journal, first, second)) {
                    h.initializeState(snapshot);
                    h.open();
                    process(h, "user.left");
                    assertCommitted(h);
                    assertThat(CALLS.get()).isEqualTo(2);
                }
            }
        } finally {
            snapshot.discardState();
        }
    }

    private static void assertCommitted(
            KeyedOneInputStreamOperatorTestHarness<Long, String, Object> h) throws Exception {
        MemoryObject memory = shortTermMemory(h);
        assertThat(memory.get("user.left").getValue()).isEqualTo(1);
        assertThat(memory.get("user.right").getValue()).isEqualTo(2);
        assertThat(memory.get("user").getFields())
                .containsExactlyInAnyOrderEntriesOf(Map.of("left", 1, "right", 2));
        // Replay may skip the wait. Use the output order of this run to identify its last writer.
        List<Object> outputs = h.extractOutputValues();
        assertThat(outputs).containsExactlyInAnyOrder(1, 2);
        assertThat(memory.get("counter").getValue()).isEqualTo(outputs.get(1));
    }

    private static MemoryObject pendingWrites(RunnerContext ctx) throws Exception {
        ctx.getSensoryMemory().set("partial", 1);
        MemoryObject memory = ctx.getShortTermMemory();
        memory.set("partial", 1);
        ctx.sendEvent(new OutputEvent(2));
        return memory;
    }

    public static void setParent(Event event, RunnerContext ctx) throws Exception {
        CALLS.incrementAndGet();
        pendingWrites(ctx).set("user", 2);
        secondAccess.countDown();
    }

    public static void setChild(Event event, RunnerContext ctx) throws Exception {
        pendingWrites(ctx).set("user.left", 2);
        secondAccess.countDown();
    }

    public static void createObject(Event event, RunnerContext ctx) throws Exception {
        pendingWrites(ctx).newObject("user");
        secondAccess.countDown();
    }

    @ParameterizedTest
    @CsvSource({
        "false,user.left,setParent",
        "true,user.left,setParent",
        "false,user,setChild",
        "true,user,setChild",
        "false,user,createObject",
        "true,user,createObject"
    })
    void conflictRejectsTheWholeAction(boolean rocksDb, String firstPath, String second)
            throws Exception {
        var journal = new InMemoryActionStateStore(false);
        try (var h = harness(rocksDb, true, journal, input("first"), input(second))) {
            h.open();
            assertThatThrownBy(() -> process(h, firstPath))
                    .hasRootCauseInstanceOf(IllegalArgumentException.class);
            var state = state(h);
            var committed = state.getShortTermMemState();
            // Only the winner publishes output and its marker in both memories.
            List<Object> outputs = h.extractOutputValues();
            assertThat(outputs).hasSize(1);
            assertThat(outputs.get(0)).isIn(1, 2);
            boolean firstWon = outputs.get(0).equals(1);
            for (var store : List.of(committed, state.getSensoryMemState())) {
                assertThat(store.contains("counter")).isEqualTo(firstWon);
                assertThat(store.contains("partial")).isEqualTo(!firstWon);
            }
            if (firstWon) {
                assertThat(committed.get(firstPath).getValue()).isEqualTo(1);
            } else if (second.equals("createObject")) {
                assertThat(committed.get("user").isValue()).isFalse();
            } else {
                String path = second.equals("setChild") ? "user.left" : "user";
                assertThat(committed.get(path).getValue()).isEqualTo(2);
            }
            assertThat(committed.contains("user.left"))
                    .isEqualTo(
                            firstWon ? firstPath.equals("user.left") : second.equals("setChild"));
            assertThat(journal.getKeyedActionStates().get(0L).values())
                    .filteredOn(ActionState::isCompleted)
                    .hasSize(1);
        }
    }

    public static void replace(Event event, RunnerContext ctx) throws Exception {
        ctx.getShortTermMemory().newObject("user", true).set("name", "Alice");
        if (ContinuationActionExecutor.isContinuationSupported()) {
            awaitSecond(ctx);
        } else {
            secondAccess.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitOverwriteCanReplaceAConcurrentlyCommittedValue(boolean rocksDb) throws Exception {
        // Both writes start against an empty tree. Arrange for the value to commit first.
        boolean yields = ContinuationActionExecutor.isContinuationSupported();
        try (var h =
                harness(
                        rocksDb,
                        true,
                        null,
                        input(yields ? "replace" : "first"),
                        input(yields ? "setParent" : "replace"))) {
            h.open();
            process(h, "user");
            assertThat(shortTermMemory(h).get("user").getFields())
                    .containsOnly(Map.entry("name", "Alice"));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void replayChecksSavedWritesAgainstEarlierCommits(boolean rocksDb, boolean parallel)
            throws Exception {
        // Both saved Actions address the first input on key 0. The second result would
        // replace the object created by the first, so its output must stay unpublished.
        var event = new InputEvent("user.left");
        String keyIdentity =
                ActionStateUtil.generateBusinessKeyIdentity(0L, LongSerializer.INSTANCE);
        event.setOccurrenceId(RuntimeIdentity.deriveRootEventOccurrenceId(keyIdentity, 0L));
        Action first = input("first");
        Action second = input("setParent");
        var journal = new InMemoryActionStateStore(false);
        var child = new ActionState(event);
        child.addShortTermMemoryUpdate(new MemoryUpdate("user.left", 1));
        child.markCompleted();
        journal.put(0L, 0L, first, event, child);
        var parent = new ActionState(event);
        parent.addShortTermMemoryUpdate(new MemoryUpdate("user", 2));
        parent.addEvent(new OutputEvent("second"));
        parent.markCompleted();
        journal.put(0L, 0L, second, event, parent);

        CALLS.set(0);
        try (var h = harness(rocksDb, parallel, journal, first, second)) {
            h.open();
            assertThatThrownBy(() -> process(h, "user.left"))
                    .hasRootCauseMessage("Cannot overwrite object with value: user");
            assertThat(h.extractOutputValues()).isEmpty();
            assertThat(CALLS.get()).isZero();
        }
    }

    private static MemoryObject shortTermMemory(
            KeyedOneInputStreamOperatorTestHarness<Long, String, Object> h) {
        return new MemoryObjectImpl(
                MemoryObject.MemoryType.SHORT_TERM,
                state(h).createMemoryContext().getShortTermMemStore(),
                MemoryObjectImpl.ROOT_KEY,
                new ArrayList<>());
    }

    private static OperatorStateManager state(
            KeyedOneInputStreamOperatorTestHarness<Long, String, Object> h) {
        var op = (ActionExecutionOperator<?, ?>) h.getOperator();
        op.setCurrentKey(0L);
        return op.getOperatorStateManager();
    }

    private static void process(
            KeyedOneInputStreamOperatorTestHarness<Long, String, Object> h, String input)
            throws Exception {
        h.processElement(new StreamRecord<>(input));
        ((ActionExecutionOperator<?, ?>) h.getOperator()).waitInFlightEventsFinished();
    }

    private static Action input(String method) throws Exception {
        return action(method, InputEvent.EVENT_TYPE);
    }

    private static Action action(String method, String trigger) throws Exception {
        return new Action(
                method,
                new JavaFunction(
                        ConcurrentMemoryUpdateTest.class,
                        method,
                        new Class<?>[] {Event.class, RunnerContext.class}),
                List.of(trigger));
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, String, Object> harness(
            boolean rocksDb, boolean parallel, InMemoryActionStateStore journal, Action... actions)
            throws Exception {
        secondAccess = new CountDownLatch(1);
        var config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);
        Map<String, Action> byName = new LinkedHashMap<>();
        for (Action action : actions) {
            byName.put(action.getName(), action);
        }
        var h =
                new KeyedOneInputStreamOperatorTestHarness<Long, String, Object>(
                        new ActionExecutionOperatorFactory<>(
                                new AgentPlan(byName, Map.of(), config), true, journal),
                        v -> 0L,
                        Types.LONG);
        h.setStateBackend(rocksDb ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
        return h;
    }
}
