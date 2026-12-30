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

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.annotation.ChatModelConnection;
import org.apache.flink.agenticstreams.api.annotation.ChatModelSetup;
import org.apache.flink.agenticstreams.api.annotation.Tool;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Agent example that integrates an external Ollama chat model into Flink Agents.
 *
 * <p>This class demonstrates how to:
 *
 * <ul>
 *   <li>Declare a chat model connection using {@link ChatModelConnection} metadata pointing to an
 *       implementation of {@link BaseChatModelConnection}
 *   <li>Declare a chat model setup using {@link ChatModelSetup} metadata pointing to an
 *       implementation of {@link BaseChatModelSetup}
 *   <li>Expose callable tools via {@link Tool} annotated static methods (temperature conversion,
 *       BMI, random number)
 *   <li>Fetch a chat model from the {@link RunnerContext} and perform a single-turn chat
 *   <li>Emit the model response as an {@link OutputEvent}
 * </ul>
 *
 * <p>The {@code ollamaChatModel()} method publishes a resource with type {@link
 * ResourceType#CHAT_MODEL} so it can be retrieved at runtime inside the {@code process} action. The
 * resource is configured with the connection name, the model name and the list of tool names that
 * the model is allowed to call.
 */
public class ChatModelIntegrationAgent extends Agent {
    public static final String OLLAMA_MODEL = "qwen3.5:2b";

    @ChatModelConnection
    public static ResourceDescriptor chatModelConnection() {
        String provider = System.getProperty("MODEL_PROVIDER", "OLLAMA");
        if (provider.equals("OLLAMA")) {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_CONNECTION)
                    .addInitialArgument("host", "http://localhost:11434")
                    .addInitialArgument("timeout", 240)
                    .build();
        } else if (provider.equals("OPENAI")) {
            String apiKey = System.getenv().get("OPENAI_API_KEY");
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION)
                    .addInitialArgument("api_key", apiKey)
                    .build();
        } else if (provider.equals("OPENAI_RESPONSES")) {
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.ChatModel.OPENAI_RESPONSES_CONNECTION)
                    .addInitialArgument("api_key", System.getenv().get("OPENAI_API_KEY"))
                    .build();
        } else if (provider.equals("AZURE_OPENAI")) {
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.ChatModel.AZURE_OPENAI_CONNECTION)
                    .addInitialArgument("api_key", System.getenv().get("AZURE_OPENAI_API_KEY"))
                    .addInitialArgument(
                            "api_version", System.getenv().get("AZURE_OPENAI_API_VERSION"))
                    .addInitialArgument(
                            "azure_endpoint", System.getenv().get("AZURE_OPENAI_ENDPOINT"))
                    .addInitialArgument("azure_url_path_mode", "LEGACY")
                    .build();
        } else if (provider.equals("ANTHROPIC")) {
            String apiKey = System.getenv().get("ANTHROPIC_API_KEY");
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.ChatModel.ANTHROPIC_CONNECTION)
                    .addInitialArgument("api_key", apiKey)
                    .addInitialArgument("timeout", Duration.ofSeconds(240))
                    .build();
        } else {
            throw new RuntimeException(String.format("Unknown model provider %s", provider));
        }
    }

    @ChatModelSetup
    public static ResourceDescriptor chatModel() {
        String provider = System.getProperty("MODEL_PROVIDER", "OLLAMA");

        if (provider.equals("OLLAMA")) {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                    .addInitialArgument("connection", "chatModelConnection")
                    .addInitialArgument("model", OLLAMA_MODEL)
                    .addInitialArgument("think", false)
                    .addInitialArgument("keep_alive", "5m")
                    .addInitialArgument("additional_kwargs", Map.of("seed", 42))
                    .addInitialArgument(
                            "tools",
                            List.of("calculateBMI", "convertTemperature", "createRandomNumber"))
                    .build();
        } else if (provider.equals("ANTHROPIC")) {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.ANTHROPIC_SETUP)
                    .addInitialArgument("connection", "chatModelConnection")
                    .addInitialArgument("model", "claude-sonnet-4-6")
                    .addInitialArgument(
                            "tools",
                            List.of("calculateBMI", "convertTemperature", "createRandomNumber"))
                    .build();
        } else if (provider.equals("OPENAI")) {
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP)
                    .addInitialArgument("connection", "chatModelConnection")
                    .addInitialArgument("model", "gpt-4o-mini")
                    .addInitialArgument(
                            "tools",
                            List.of("calculateBMI", "convertTemperature", "createRandomNumber"))
                    .build();
        } else if (provider.equals("OPENAI_RESPONSES")) {
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.ChatModel.OPENAI_RESPONSES_SETUP)
                    .addInitialArgument("connection", "chatModelConnection")
                    .addInitialArgument("model", "gpt-4o-mini")
                    .addInitialArgument(
                            "tools",
                            List.of("calculateBMI", "convertTemperature", "createRandomNumber"))
                    .build();
        } else if (provider.equals("AZURE_OPENAI")) {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.AZURE_OPENAI_SETUP)
                    .addInitialArgument("connection", "chatModelConnection")
                    .addInitialArgument("model", System.getenv().get("AZURE_OPENAI_DEPLOYMENT"))
                    .addInitialArgument(
                            "tools",
                            List.of("calculateBMI", "convertTemperature", "createRandomNumber"))
                    .build();
        } else {
            throw new RuntimeException(String.format("Unknown model provider %s", provider));
        }
    }

    @Tool(description = "Converts temperature between Celsius and Fahrenheit")
    public static double convertTemperature(
            @ToolParam(name = "value", description = "Temperature value to convert") Double value,
            @ToolParam(
                            name = "fromUnit",
                            description = "Source unit ('C' for Celsius or 'F' for Fahrenheit)")
                    String fromUnit,
            @ToolParam(
                            name = "toUnit",
                            description = "Target unit ('C' for Celsius or 'F' for Fahrenheit)")
                    String toUnit) {

        fromUnit = fromUnit.toUpperCase();
        toUnit = toUnit.toUpperCase();

        if (fromUnit.equals(toUnit)) {
            return value;
        }

        if (fromUnit.contains("C") && toUnit.contains("F")) {
            return (value * 9 / 5) + 32;
        } else if (fromUnit.contains("F") && toUnit.contains("C")) {
            return (value - 32) * 5 / 9;
        } else {
            throw new IllegalArgumentException("Invalid temperature units. Use 'C' or 'F'");
        }
    }

    @Tool(description = "Calculates Body Mass Index (BMI)")
    public static double calculateBMI(
            @ToolParam(name = "weightKg", description = "Weight in kilograms") Double weightKg,
            @ToolParam(name = "heightM", description = "Height in meters") Double heightM) {

        if (weightKg <= 0 || heightM <= 0) {
            throw new IllegalArgumentException("Weight and height must be positive values");
        }
        return weightKg / (heightM * heightM);
    }

    static final Set<String> randomNumbers = ConcurrentHashMap.newKeySet();

    @Tool(description = "Create a random number")
    public static int createRandomNumber() {
        int number = ThreadLocalRandom.current().nextInt(1000, 10000);
        randomNumbers.add(Integer.toString(number));
        return number;
    }

    @Action(EventType.InputEvent)
    public static void process(Event event, RunnerContext ctx) throws Exception {
        InputEvent inputEvent = InputEvent.fromEvent(event);
        ctx.sendEvent(
                new ChatRequestEvent(
                                "chatModel",
                                Collections.singletonList(
                                        new ChatMessage(
                                                MessageRole.USER, (String) inputEvent.getInput())))
                        .withUserContext(Map.of("prompt", inputEvent.getInput())));
    }

    @Action(EventType.ChatResponseEvent)
    public static void processChatResponse(Event event, RunnerContext ctx) {
        ChatResponseEvent chatResponse = ChatResponseEvent.fromEvent(event);
        // Flink 1.20's Kryo serializer copies map outputs using put().
        Map<String, Object> output = new HashMap<>();
        output.put("prompt", chatResponse.getUserContext().get("prompt"));
        output.put("answer", chatResponse.getResponse().getText());
        ctx.sendEvent(new OutputEvent(output));
    }
}
