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
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import java.util.Collections;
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
 *   <li>Declare a Python chat model connection using {@link ChatModelConnection} and {@link
 *       PythonResourceDescriptor}
 *   <li>Declare a Python chat model setup using {@link ChatModelSetup} and {@link
 *       PythonResourceDescriptor}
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
public class ChatModelCrossLanguageAgent extends Agent {
    public static final String OLLAMA_MODEL = "qwen3.5:2b";

    @ChatModelConnection
    public static ResourceDescriptor javaChatModelConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_CONNECTION)
                .addInitialArgument("host", "http://localhost:11434")
                .addInitialArgument("timeout", 240)
                .build();
    }

    @ChatModelConnection
    public static ResourceDescriptor pythonChatModelConnection() {
        return PythonResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.Python.OLLAMA_CONNECTION)
                .addInitialArgument("host", "http://localhost:11434")
                .addInitialArgument("timeout", 240)
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor temperatureChatModel() {
        return PythonResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.Python.OLLAMA_SETUP)
                .addInitialArgument("connection", "javaChatModelConnection")
                .addInitialArgument("model", OLLAMA_MODEL)
                .addInitialArgument("tools", List.of("convertTemperature"))
                .addInitialArgument("think", false)
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor chatModel() {
        return PythonResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.Python.OLLAMA_SETUP)
                .addInitialArgument("connection", "pythonChatModelConnection")
                .addInitialArgument("model", OLLAMA_MODEL)
                .addInitialArgument("tools", List.of("calculateBMI", "createRandomNumber"))
                .addInitialArgument("think", false)
                .build();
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
        String model;
        if (inputEvent.getInput().toString().contains("temperature")
                || inputEvent.getInput().toString().contains("degree")) {
            model = "temperatureChatModel";
        } else {
            model = "chatModel";
        }
        ctx.sendEvent(
                new ChatRequestEvent(
                                model,
                                Collections.singletonList(
                                        new ChatMessage(
                                                MessageRole.USER, (String) inputEvent.getInput())))
                        .withUserContext(Map.of("prompt", inputEvent.getInput())));
    }

    @Action(EventType.ChatResponseEvent)
    public static void processChatResponse(Event event, RunnerContext ctx) {
        ChatResponseEvent chatResponse = ChatResponseEvent.fromEvent(event);
        ctx.sendEvent(
                new OutputEvent(
                        Map.of(
                                "prompt", chatResponse.getUserContext().get("prompt"),
                                "answer", chatResponse.getResponse().getText())));
    }
}
