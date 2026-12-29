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
package org.apache.flink.agenticstreams.integration.test;

import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ToolResponseEvent;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An application can build a tool response event from immutable collections. The event must still
 * go through the operator's queue and keyed state, which use Kryo, on the Flink line under test.
 * The older line cannot restore {@code List.of} and {@code Map.of} by reflection.
 */
@Timeout(120)
class ToolResponseEventStateE2ETest {

    /** Sends an application-built response event and reports what a later action receives. */
    public static class ImmutableResponsesAgent extends Agent {
        @Action(InputEvent.EVENT_TYPE)
        public static void send(Event event, RunnerContext ctx) {
            ToolResponse ok =
                    ToolResponse.success(List.of(new TextBlock("first")))
                            .withMetadata(Map.of("k", "v"))
                            .withCall("c1", "tool-a");
            ToolResponse failed =
                    ToolResponse.error("second").withMetadata(Map.of()).withCall("c2", "tool-b");
            ctx.sendEvent(
                    new ToolResponseEvent(
                            UUID.randomUUID(), Collections.unmodifiableList(List.of(ok, failed))));
        }

        @Action(ToolResponseEvent.EVENT_TYPE)
        public static void receive(Event event, RunnerContext ctx) {
            List<ToolResponse> responses = ToolResponseEvent.fromEvent(event).getResponses();
            List<String> seen = new ArrayList<>();
            for (ToolResponse response : responses) {
                seen.add(
                        response.getCallId()
                                + "/"
                                + response.getToolName()
                                + "/"
                                + response.isSuccess()
                                + "/"
                                + response.getText()
                                + "/"
                                + response.getMetadata());
            }
            ctx.sendEvent(new OutputEvent(String.join(";", seen)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anApplicationBuiltResponseEventSurvivesQueueAndState(boolean rocksDb) throws Exception {
        Configuration config = new Configuration();
        config.setString("state.backend.type", rocksDb ? "rocksdb" : "hashmap");
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment(config);
        env.setParallelism(1);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        DataStream<String> input = env.fromData("go");
        DataStream<Object> output =
                agentsEnv
                        .fromDataStream(input, value -> value)
                        .apply(new ImmutableResponsesAgent())
                        .toDataStream();

        List<Object> results = new ArrayList<>();
        try (CloseableIterator<Object> iterator = output.collectAsync()) {
            env.execute("tool-response-event-state");
            while (iterator.hasNext()) {
                results.add(iterator.next());
            }
        }

        assertThat(results).containsExactly("c1/tool-a/true/first/{k=v};c2/tool-b/false/second/{}");
    }
}
