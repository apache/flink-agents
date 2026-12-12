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

package org.apache.flink.agents.integration.test;

import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.integration.test.EmbeddingIntegrationAgent.OLLAMA_MODEL;
import static org.apache.flink.agents.integration.test.OllamaPreparationUtils.hasApiKey;
import static org.apache.flink.agents.integration.test.OllamaPreparationUtils.pullModel;

/**
 * Example application that applies {@link EmbeddingIntegrationAgent} to a DataStream of prompts.
 */
public class EmbeddingIntegrationTest {
    private static final String OLLAMA = "OLLAMA";

    @ParameterizedTest()
    @ValueSource(strings = {"OLLAMA", "OPENAI"})
    public void testEmbeddingIntegration(String provider) throws Exception {
        Assumptions.assumeTrue(
                OLLAMA.equals(provider) ? pullModel(OLLAMA_MODEL) : hasApiKey(provider),
                String.format(
                        "Server or authentication information is not provided for %s", provider));

        System.setProperty("MODEL_PROVIDER", provider);
        try {

            // Create the execution environment
            StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
            env.setParallelism(1);

            List<String> inputs = List.of("Machine learning", "Space exploration");
            DataStream<String> inputStream = env.fromCollection(inputs);

            // Create agents execution environment
            AgentsExecutionEnvironment agentsEnv =
                    AgentsExecutionEnvironment.getExecutionEnvironment(env);

            // Apply agent to the DataStream and use the prompt itself as the key
            DataStream<Object> outputStream =
                    agentsEnv
                            .fromDataStream(
                                    inputStream, (KeySelector<String, String>) value -> value)
                            .apply(new EmbeddingIntegrationAgent())
                            .toDataStream();

            Map<String, float[]> vectors = new HashMap<>();
            try (CloseableIterator<Object> results = outputStream.collectAsync()) {
                agentsEnv.execute();
                while (results.hasNext()) {
                    Map<?, ?> result = (Map<?, ?>) results.next();
                    float[] vector = (float[]) result.get("embedding");
                    Assertions.assertNull(vectors.put((String) result.get("text"), vector));
                    boolean nonzero = false;
                    for (float value : vector) {
                        Assertions.assertTrue(Float.isFinite(value));
                        nonzero |= value != 0;
                    }
                    Assertions.assertTrue(nonzero);
                }
            }
            Assertions.assertEquals(inputs.size(), vectors.size());
            float[] first = vectors.get(inputs.get(0));
            float[] second = vectors.get(inputs.get(1));
            Assertions.assertEquals(first.length, second.length);
            Assertions.assertFalse(Arrays.equals(first, second));
        } finally {
            System.clearProperty("MODEL_PROVIDER");
        }
    }
}
