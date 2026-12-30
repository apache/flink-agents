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
package org.apache.flink.agenticstreams.runtime.env;

import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.RestartStrategyOptions;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.apache.flink.util.ExceptionUtils;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Executes jobs whose agent operator carries a declared output type, so the type configured on the
 * operator factory at graph-build time reaches the running operator.
 */
class DeclaredOutputTypeExecutionTest {

    /** Emits the length of each input string as an {@link Integer}. */
    public static class LengthAgent extends Agent {
        @Action(EventType.InputEvent)
        public static void handle(Event event, RunnerContext ctx) {
            String input = (String) InputEvent.fromEvent(event).getInput();
            ctx.sendEvent(new OutputEvent(input.length()));
        }
    }

    private static StreamExecutionEnvironment environment() {
        Configuration config =
                new Configuration().set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment(config);
        env.setParallelism(1);
        return env;
    }

    private static <T> DataStream<T> typedOutput(
            StreamExecutionEnvironment env, Class<T> outputType) {
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        return agentsEnv
                .fromDataStream(env.fromData(List.of("a", "bb", "ccc")), value -> value)
                .apply(new LengthAgent())
                .toDataStream(outputType);
    }

    @Test
    void emitsOutputsMatchingTheDeclaredType() throws Exception {
        try (StreamExecutionEnvironment env = environment()) {
            List<Integer> results = new ArrayList<>();
            try (CloseableIterator<Integer> iterator =
                    typedOutput(env, Integer.class).executeAndCollect()) {
                iterator.forEachRemaining(results::add);
            }

            assertThat(results).containsExactlyInAnyOrder(1, 2, 3);
        }
    }

    @Test
    void rejectsOutputsNotMatchingTheDeclaredType() throws Exception {
        try (StreamExecutionEnvironment env = environment()) {
            DataStream<String> output = typedOutput(env, String.class);

            assertThatThrownBy(
                            () -> {
                                try (CloseableIterator<String> iterator =
                                        output.executeAndCollect()) {
                                    iterator.forEachRemaining(value -> {});
                                }
                            })
                    .satisfies(
                            thrown ->
                                    assertThat(
                                                    ExceptionUtils.findThrowableWithMessage(
                                                            thrown,
                                                            "but the agent output type was declared"
                                                                    + " as java.lang.String"))
                                            .isPresent());
        }
    }
}
