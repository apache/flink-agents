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

package org.apache.flink.agenticstreams.integration.test.yaml;

import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.integration.test.OllamaPreparationUtils;
import org.apache.flink.agenticstreams.integration.test.yaml.YamlChatActions.YamlChatInput;
import org.apache.flink.agenticstreams.integration.test.yaml.YamlChatActions.YamlChatOutput;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Run YAML-declared agents by name through the Flink runner with Ollama. */
public class YamlLoaderIntegrationTest extends OllamaPreparationUtils {

    @BeforeAll
    static void prepareModel() throws IOException, InterruptedException {
        pullModel("qwen3.5:2b");
    }

    @Test
    public void testSingleYamlAgent() throws Exception {
        YamlChatActions.STOCK_LOOKUPS.clear();
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agentsEnv.loadYaml(yamlFixture("yaml_test_agent.yaml"));

        DataStream<YamlChatInput> inputs =
                env.fromData(
                        new YamlChatInput(
                                1,
                                "Use getStock to look up the stock quantity for SKU AX-104. Reply with the quantity only."),
                        new YamlChatInput(2, "Reply with just the word cat."));
        DataStream<Object> output =
                agentsEnv
                        .fromDataStream(inputs, (KeySelector<YamlChatInput, Integer>) v -> v.id)
                        .apply("yaml_test_agent")
                        .toDataStream();

        Map<Integer, String> answers = collectAnswers(agentsEnv, output);
        Assertions.assertEquals(
                Set.of("AX-104"), YamlChatActions.STOCK_LOOKUPS, "SKUs queried via getStock");
        Assertions.assertEquals(Map.of(1, "137", 2, "cat"), answers);
    }

    /** Both stages share the connection and response action declared at file scope. */
    @Test
    public void testChainedYamlAgents() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agentsEnv.loadYaml(yamlFixture("yaml_multi_agent.yaml"));

        DataStream<YamlChatInput> inputs =
                env.fromData(
                        new YamlChatInput(
                                1,
                                "Extract the order number from 'Please track order 4827.' Reply with digits only."));
        DataStream<YamlChatOutput> extracted =
                agentsEnv
                        .fromDataStream(inputs, (KeySelector<YamlChatInput, Integer>) v -> v.id)
                        .apply("extractor_agent")
                        .toDataStream()
                        .map(o -> (YamlChatOutput) o)
                        .returns(TypeInformation.of(YamlChatOutput.class));
        DataStream<Object> formatted =
                agentsEnv
                        .fromDataStream(extracted, (KeySelector<YamlChatOutput, Integer>) v -> v.id)
                        .apply("formatter_agent")
                        .toDataStream();

        Assertions.assertEquals(Map.of(1, "ORD-4827"), collectAnswers(agentsEnv, formatted));
    }

    private static Path yamlFixture(String name) {
        URL resource = YamlLoaderIntegrationTest.class.getClassLoader().getResource("yaml/" + name);
        Objects.requireNonNull(resource, "fixture not found on classpath: yaml/" + name);
        return Paths.get(resource.getPath());
    }

    private static Map<Integer, String> collectAnswers(
            AgentsExecutionEnvironment agentsEnv, DataStream<Object> output) throws Exception {
        Map<Integer, String> answers = new HashMap<>();
        try (CloseableIterator<Object> results = output.collectAsync()) {
            agentsEnv.execute();
            while (results.hasNext()) {
                YamlChatOutput record = (YamlChatOutput) results.next();
                Assertions.assertNull(
                        answers.put(record.id, record.answer.trim()),
                        "Duplicate output for " + record.id);
            }
        }
        return answers;
    }
}
