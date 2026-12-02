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

package org.apache.flink.agents.runtime;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.configuration.AgentConfigOptions;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperator;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperatorFactory;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.PipelineOptions;
import org.apache.flink.configuration.RestartStrategyOptions;
import org.apache.flink.configuration.StateRecoveryOptions;
import org.apache.flink.core.execution.JobClient;
import org.apache.flink.core.execution.SavepointFormatType;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.sink.legacy.SinkFunction;
import org.apache.flink.streaming.api.functions.source.legacy.RichParallelSourceFunction;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that an agent runs when the job disables generic types ({@code
 * pipeline.generic-types=false}), as production jobs commonly do to avoid silent Kryo fallback.
 */
@Timeout(60)
class GenericTypesDisabledTest {
    private static final String FINISH_EVENT = "finish";

    @Test
    void runsAgentWithGenericTypesDisabled() throws Exception {
        Configuration config = new Configuration();
        config.set(PipelineOptions.GENERIC_TYPES, false);
        config.set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        try (StreamExecutionEnvironment env =
                StreamExecutionEnvironment.getExecutionEnvironment(config)) {
            env.setParallelism(1);
            // Checkpointing makes the operator snapshot its keyed and union list state.
            env.enableCheckpointing(50);
            DataStream<Long> output =
                    CompileUtils.connectToAgent(
                            env.fromData(List.of(1L, 2L, 1L, 2L)).keyBy(value -> value),
                            createPlan(),
                            Types.LONG,
                            null);
            List<Long> results = new ArrayList<>();
            try (CloseableIterator<Long> iterator = output.executeAndCollect()) {
                iterator.forEachRemaining(results::add);
            }
            assertThat(results).containsExactlyInAnyOrder(101L, 102L, 201L, 202L);
        }
    }

    @Test
    void restoresAJavaJobFromSavepoint(@TempDir Path directory) throws Exception {
        Configuration config =
                new Configuration()
                        .set(PipelineOptions.GENERIC_TYPES, false)
                        .set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        String savepoint;
        try (var environment = StreamExecutionEnvironment.getExecutionEnvironment(config)) {
            Path output = directory.resolve("original");
            JobClient job = startJob(environment, output);
            try {
                awaitOutput(output, "101");
                savepoint =
                        job.triggerSavepoint(
                                        directory.toUri().toString(), SavepointFormatType.CANONICAL)
                                .get(20, TimeUnit.SECONDS);
            } finally {
                job.cancel().get(20, TimeUnit.SECONDS);
            }
        }

        config.set(StateRecoveryOptions.SAVEPOINT_PATH, savepoint);
        try (var environment = StreamExecutionEnvironment.getExecutionEnvironment(config)) {
            Path output = directory.resolve("restored");
            JobClient job = startJob(environment, output);
            try {
                awaitOutput(output, "102");
            } finally {
                job.cancel().get(20, TimeUnit.SECONDS);
            }
        }
    }

    private static JobClient startJob(StreamExecutionEnvironment environment, Path output)
            throws Exception {
        environment.setParallelism(1);
        environment.enableCheckpointing(1000);
        var input = environment.addSource(new SingleInputSource()).uid("source");
        CompileUtils.connectToAgent(input.keyBy(value -> value), createPlan(), Types.LONG, "agent")
                .addSink(new OutputSink(output.toString()))
                .uid("sink");
        return environment.executeAsync();
    }

    private static void awaitOutput(Path output, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (Files.exists(output) && expected.equals(Files.readString(output))) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(output).hasContent(expected);
    }

    private static final class SingleInputSource extends RichParallelSourceFunction<Long> {
        private volatile boolean running = true;

        @Override
        public void run(SourceContext<Long> context) throws Exception {
            synchronized (context.getCheckpointLock()) {
                context.collect(1L);
            }
            while (running) {
                Thread.sleep(20);
            }
        }

        @Override
        public void cancel() {
            running = false;
        }
    }

    private static final class OutputSink implements SinkFunction<Long> {
        private final String path;

        private OutputSink(String path) {
            this.path = path;
        }

        @Override
        public void invoke(Long value, Context context) throws Exception {
            Files.writeString(Path.of(path), value.toString());
        }
    }

    @Test
    void restoresPendingWorkAndMemoryWithGenericTypesDisabled() throws Exception {
        OperatorSubtaskState snapshot;
        try (var harness = harness()) {
            harness.open();
            harness.processElement(new StreamRecord<>(1L));
            ((ActionExecutionOperator<?, ?>) harness.getOperator()).waitInFlightEventsFinished();
            assertThat(harness.extractOutputValues()).containsExactly(101L);

            harness.processElement(new StreamRecord<>(1L));
            harness.processElement(new StreamRecord<>(1L));
            snapshot = harness.snapshot(1, 1);
        }

        try (var harness = harness()) {
            harness.initializeState(snapshot);
            harness.open();
            ((ActionExecutionOperator<?, ?>) harness.getOperator()).waitInFlightEventsFinished();
            assertThat(harness.extractOutputValues()).containsExactly(102L, 103L);
        }

        try (var harness = harness(createPlan(), true)) {
            assertThatThrownBy(() -> harness.initializeState(snapshot))
                    .hasStackTraceContaining("Restore requires the same pipeline.generic-types");
        }
    }

    @Test
    void refusesDurableStateBeforeStartingTheBackend() throws Exception {
        AgentPlan plan = createPlan();
        plan.getConfig().set(AgentConfigOptions.ACTION_STATE_STORE_BACKEND, "kafka");
        try (var harness = harness(plan, false)) {
            assertThatThrownBy(harness::open)
                    .hasStackTraceContaining(
                            "Durable action state requires pipeline.generic-types=true");
        }
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness()
            throws Exception {
        return harness(createPlan(), false);
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness(
            AgentPlan plan, boolean genericTypesEnabled) throws Exception {
        var harness =
                new KeyedOneInputStreamOperatorTestHarness<Long, Long, Object>(
                        new ActionExecutionOperatorFactory(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        Types.LONG);
        harness.getExecutionConfig()
                .configure(
                        new Configuration().set(PipelineOptions.GENERIC_TYPES, genericTypesEnabled),
                        GenericTypesDisabledTest.class.getClassLoader());
        return harness;
    }

    private static AgentPlan createPlan() throws Exception {
        Action first =
                new Action(
                        "countVisits",
                        new JavaFunction(
                                Agent.class,
                                "countVisits",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        List.of(InputEvent.EVENT_TYPE));
        Action finish =
                new Action(
                        "finish",
                        new JavaFunction(
                                Agent.class,
                                "finish",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        List.of(FINISH_EVENT));
        AgentPlan plan = new AgentPlan(Map.of("countVisits", first, "finish", finish), Map.of());
        plan.getConfig().set(AgentConfigOptions.TRACE_LOG_TARGETS, Collections.emptyList());
        return plan;
    }

    /** Public actions resolved by the runtime through JavaFunction. */
    public static class Agent {
        public static void countVisits(Event event, RunnerContext context) throws Exception {
            long key = (Long) InputEvent.fromEvent(event).getInput();
            MemoryObject memory = context.getShortTermMemory();
            MemoryObject previous = memory.get("visits");
            long visits = previous == null ? 1L : (Long) previous.getValue() + 1;
            memory.set("visits", visits);
            context.getSensoryMemory().set("result", key * 100 + visits);
            context.sendEvent(new Event(FINISH_EVENT));
        }

        public static void finish(Event event, RunnerContext context) throws Exception {
            context.sendEvent(new OutputEvent(context.getSensoryMemory().get("result").getValue()));
        }
    }
}
