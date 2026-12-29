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
package org.apache.flink.agenticstreams.runtime.memory;

import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions.TtlUpdate;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions.TtlVisibility;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Integration test for Short-Term Memory TTL functionality. */
class ShortTermMemoryTTLIntegrationTest {

    private static final String MEMORY_KEY = "test_key";

    public static class TTLTestAgent extends Agent {

        @Action(EventType.InputEvent)
        public static void input(org.apache.flink.agenticstreams.api.Event event, RunnerContext ctx)
                throws Exception {
            var memory = ctx.getShortTermMemory();
            if ("write".equals(InputEvent.fromEvent(event).getInput())) {
                memory.set("value", 1);
                ctx.sendEvent(new OutputEvent(memory.get("value").getValue()));
            } else {
                // Wait only after the first input has committed the state.
                Thread.sleep(200);
                ctx.sendEvent(new OutputEvent(memory.get("value") == null ? "expired" : "present"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ttlExpiresThroughTheExecutionEnvironment(boolean explicitOptions) throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        AgentsExecutionEnvironment agents = AgentsExecutionEnvironment.getExecutionEnvironment(env);
        AgentConfiguration config = (AgentConfiguration) agents.getConfig();
        config.set(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL, Duration.ofMillis(50));
        if (explicitOptions) {
            config.set(
                    ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL_UPDATE_TYPE,
                    TtlUpdate.ON_CREATE_AND_WRITE);
            config.set(
                    ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL_VISIBILITY,
                    TtlVisibility.NEVER_RETURN_EXPIRED);
        }
        DataStream<Object> output =
                agents.fromDataStream(env.fromElements("write", "read"), x -> MEMORY_KEY)
                        .apply(new TTLTestAgent())
                        .toDataStream();
        List<String> results = new ArrayList<>();
        try (var iterator = output.map(Object::toString).executeAndCollect()) {
            iterator.forEachRemaining(results::add);
        }
        assertEquals(List.of("1", "expired"), results);
    }
}
