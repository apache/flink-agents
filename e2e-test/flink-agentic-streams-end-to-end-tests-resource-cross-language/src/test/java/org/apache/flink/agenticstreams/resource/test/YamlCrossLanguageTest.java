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

package org.apache.flink.agenticstreams.resource.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.event.ToolRequestEvent;
import org.apache.flink.agenticstreams.api.logger.TraceLogOptions;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.apache.flink.agenticstreams.resource.test.ChatModelCrossLanguageAgent.OLLAMA_MODEL;
import static org.apache.flink.agenticstreams.resource.test.CrossLanguageTestPreparationUtils.pullModel;
import static org.assertj.core.api.Assertions.assertThat;

/** Load Python actions, a Python tool and a Python chat model through the Java YAML loader. */
public class YamlCrossLanguageTest {

    @Test
    void testYamlCrossLanguageAgent(@TempDir Path traces) throws Exception {
        pullModel(OLLAMA_MODEL);
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        DataStream<String> inputs =
                env.fromData(
                        "Use the calculate_bmi tool with weight_kg=70 and height_m=1.75. Return just the BMI.",
                        "Reply with just the word cat.");

        AgentsExecutionEnvironment agents = AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agents.getConfig().set(TraceLogOptions.BASE_DIR, traces.toString());
        agents.loadYaml(
                Path.of(getClass().getResource("/yaml/yaml_cross_language_agent.yaml").toURI()));
        DataStream<Object> output =
                agents.fromDataStream(inputs, (KeySelector<String, String>) value -> "orderKey")
                        .apply("yaml_cross_language_agent")
                        .toDataStream();

        List<String> responses = new ArrayList<>();
        try (CloseableIterator<Object> results = output.collectAsync()) {
            agents.execute();
            results.forEachRemaining(value -> responses.add(value.toString()));
        }
        assertThat(responses)
                .hasSize(2)
                .anyMatch(answer -> answer.contains("22"))
                .anyMatch(answer -> answer.toLowerCase().contains("cat"));

        // The model can calculate BMI by itself, so verify the cross-language tool request.
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> calls = new ArrayList<>();
        try (var files = Files.newDirectoryStream(traces, "traces-*.log")) {
            for (Path file : files) {
                for (String line : Files.readAllLines(file)) {
                    JsonNode record = mapper.readTree(line);
                    if (ToolRequestEvent.EVENT_TYPE.equals(record.path("entityName").asText())) {
                        record.at("/attributes/tool_calls").forEach(calls::add);
                    }
                }
            }
        }
        assertThat(calls)
                .anySatisfy(
                        call -> {
                            assertThat(call.path("name").asText()).isEqualTo("calculate_bmi");
                            assertThat(call.at("/input/weight_kg").asDouble()).isEqualTo(70.0);
                            assertThat(call.at("/input/height_m").asDouble()).isEqualTo(1.75);
                        });
    }
}
