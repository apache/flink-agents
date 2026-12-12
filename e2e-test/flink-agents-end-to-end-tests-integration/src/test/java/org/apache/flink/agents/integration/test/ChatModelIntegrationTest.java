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

import java.util.HashMap;
import java.util.Map;

import static org.apache.flink.agents.integration.test.ChatModelIntegrationAgent.OLLAMA_MODEL;

/**
 * Example application that applies {@link ChatModelIntegrationAgent} to a DataStream of user
 * prompts.
 */
public class ChatModelIntegrationTest extends OllamaPreparationUtils {

    private static final String OLLAMA = "OLLAMA";

    /** The Responses API case is built from OPENAI_API_KEY in {@link ChatModelIntegrationAgent}. */
    private static String apiKeyProvider(String provider) {
        return "OPENAI_RESPONSES".equals(provider) ? "OPENAI" : provider;
    }

    @ParameterizedTest()
    @ValueSource(strings = {"ANTHROPIC", "AZURE_OPENAI", "OLLAMA", "OPENAI", "OPENAI_RESPONSES"})
    public void testChatModeIntegration(String provider) throws Exception {
        Assumptions.assumeTrue(
                OLLAMA.equals(provider)
                        ? pullModel(OLLAMA_MODEL)
                        : hasApiKey(apiKeyProvider(provider)),
                String.format(
                        "Server or authentication information is not provided for %s", provider));

        System.setProperty("MODEL_PROVIDER", provider);
        try {

            // Create the execution environment
            StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
            env.setParallelism(1);

            ChatModelIntegrationAgent.randomNumbers.clear();
            String toFahrenheit =
                    "Use convertTemperature to convert 25 degrees Celsius to Fahrenheit";
            String toCelsius =
                    "Use convertTemperature to convert 98.6 degrees Fahrenheit to Celsius";
            String bmi = "Use calculateBMI for someone who is 1.75 meters tall and weighs 70 kg";
            String random = "Call createRandomNumber and report the number it returns";
            DataStream<String> inputStream = env.fromData(toFahrenheit, toCelsius, bmi, random);

            // Create agents execution environment
            AgentsExecutionEnvironment agentsEnv =
                    AgentsExecutionEnvironment.getExecutionEnvironment(env);

            DataStream<Object> outputStream =
                    agentsEnv
                            .fromDataStream(
                                    inputStream, (KeySelector<String, String>) value -> value)
                            .apply(new ChatModelIntegrationAgent())
                            .toDataStream();

            Map<String, String> answers = new HashMap<>();
            try (CloseableIterator<Object> results = outputStream.collectAsync()) {
                agentsEnv.execute();
                while (results.hasNext()) {
                    Map<?, ?> record = (Map<?, ?>) results.next();
                    String prompt = (String) record.get("prompt");
                    String answer = (String) record.get("answer");
                    Assertions.assertNull(answers.put(prompt, answer), prompt);
                }
            }
            Assertions.assertEquals(4, answers.size());
            Assertions.assertTrue(answers.get(toFahrenheit).contains("77"), answers::toString);
            Assertions.assertTrue(answers.get(toCelsius).contains("37"), answers::toString);
            Assertions.assertTrue(answers.get(bmi).contains("22"), answers::toString);
            Assertions.assertTrue(
                    ChatModelIntegrationAgent.randomNumbers.stream()
                            .anyMatch(answers.get(random).replace(",", "")::contains),
                    answers::toString);
        } finally {
            System.clearProperty("MODEL_PROVIDER");
        }
    }
}
