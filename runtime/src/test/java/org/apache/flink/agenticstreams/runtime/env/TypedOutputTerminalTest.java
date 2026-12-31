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

import org.apache.flink.agenticstreams.api.AgentBuilder;
import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.runtime.operator.ActionExecutionOperatorFactory;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.PipelineOptions;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.transformations.OneInputTransformation;
import org.apache.flink.table.api.Table;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for the typed output terminals of the remote {@link AgentBuilder}: the {@code
 * toDataStream(TypeInformation)} / {@code toDataStream(Class)} and {@code toTable(TypeInformation)}
 * / {@code toTable(Class)} overloads.
 */
class TypedOutputTerminalTest {

    /** Minimal agent so a plan can be built; the graph is inspected without executing it. */
    public static class EchoAgent extends Agent {
        @Action(EventType.InputEvent)
        public static void handle(Event event, RunnerContext ctx) {
            // Never runs: the terminal wiring is asserted at graph-construction time.
        }
    }

    /** Minimal POJO so a typed table terminal derives one physical column per field. */
    public static class Score {
        public int value;
        public String label;

        public Score() {}

        public Score(int value, String label) {
            this.value = value;
            this.label = label;
        }
    }

    private static AgentBuilder appliedBuilder() {
        return appliedBuilder(true);
    }

    private static AgentBuilder appliedBuilder(boolean genericTypesEnabled) {
        StreamExecutionEnvironment env =
                StreamExecutionEnvironment.getExecutionEnvironment(
                        new Configuration()
                                .set(PipelineOptions.GENERIC_TYPES, genericTypesEnabled));
        env.setParallelism(1);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        DataStream<String> inputStream = env.fromData(List.of("a", "b", "c"));
        // The key is irrelevant to what these tests exercise; an explicit selector keeps the
        // builder valid now that an unkeyed input without a selector is rejected.
        return agentsEnv.fromDataStream(inputStream, value -> value).apply(new EchoAgent());
    }

    @Test
    void rawDataStreamIsCachedAcrossCalls() {
        AgentBuilder builder = appliedBuilder();

        DataStream<Object> raw = builder.toDataStream();

        assertThat(raw.getType()).isEqualTo(TypeInformation.of(Object.class));
        assertThat(builder.toDataStream()).isSameAs(raw);
        assertThatThrownBy(() -> builder.toDataStream(Integer.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already declared");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void declaresTheTypeOnTheAgentOperator(boolean genericTypesEnabled) {
        AgentBuilder builder = appliedBuilder(genericTypesEnabled);

        DataStream<Integer> typed = builder.toDataStream(TypeInformation.of(Integer.class));

        assertThat(typed.getType()).isEqualTo(TypeInformation.of(Integer.class));
        assertThat(typed.getTransformation())
                .isInstanceOfSatisfying(
                        OneInputTransformation.class,
                        transform ->
                                assertThat(transform.getOperatorFactory())
                                        .isInstanceOf(ActionExecutionOperatorFactory.class));
        assertThat(builder.toDataStream(Integer.class)).isSameAs(typed);
        assertThatThrownBy(() -> builder.toDataStream(String.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already declared");
        assertThatThrownBy(builder::toDataStream)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already declared");
        assertThat(typed.getExecutionEnvironment().getStreamGraph()).isNotNull();
    }

    @Test
    void typedTableDerivesColumnsFromTypeInformation() {
        AgentBuilder builder = appliedBuilder();

        Table table = builder.toTable(TypeInformation.of(Score.class));

        // The physical schema is derived from the declared type: each POJO field becomes a column.
        assertThat(table.getResolvedSchema().getColumnNames())
                .containsExactlyInAnyOrder("value", "label");
        assertThat(builder.toDataStream(Score.class).getType())
                .isEqualTo(TypeInformation.of(Score.class));
    }

    @Test
    void typedTableClassOverloadDerivesTheSameColumns() {
        AgentBuilder builder = appliedBuilder();

        // The Class overload is a convenience that derives the TypeInformation internally.
        Table table = builder.toTable(Score.class);

        assertThat(table.getResolvedSchema().getColumnNames())
                .containsExactlyInAnyOrder("value", "label");
    }
}
