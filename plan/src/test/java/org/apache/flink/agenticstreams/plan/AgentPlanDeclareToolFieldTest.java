/*
 *
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.flink.agenticstreams.plan;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Field-based FunctionTool extraction and invocation tests. */
class AgentPlanDeclareToolFieldTest {

    private AgentPlan agentPlan;

    // Static methods to be wrapped by FunctionTool
    @org.apache.flink.agenticstreams.api.annotation.Tool(
            description = "Performs basic arithmetic operations")
    public static double calculate(
            @ToolParam(name = "a") double a,
            @ToolParam(name = "b") double b,
            @ToolParam(name = "operation") String operation) {
        switch (operation.toLowerCase()) {
            case "add":
                return a + b;
            case "subtract":
                return a - b;
            case "multiply":
                return a * b;
            case "divide":
                if (b == 0) throw new IllegalArgumentException("Division by zero");
                return a / b;
            default:
                throw new IllegalArgumentException("Unknown operation: " + operation);
        }
    }

    @org.apache.flink.agenticstreams.api.annotation.Tool(
            description = "Get weather information for a location")
    public static String getWeather(
            @ToolParam(name = "location") String location,
            @ToolParam(name = "units") String units) {
        double temp = "fahrenheit".equals(units) ? 72.0 : 22.0;
        return String.format(
                "Weather in %s: %.1f°%s, Sunny",
                location, temp, "fahrenheit".equals(units) ? "F" : "C");
    }

    static class TestAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Tool
        private final Tool calculator = createCalculatorTool();

        @org.apache.flink.agenticstreams.api.annotation.Tool
        private final Tool weather = createWeatherTool();

        @Action(EventType.InputEvent)
        public void onInput(Event e, RunnerContext ctx) {
            /* no-op */
        }

        private static Tool createCalculatorTool() {
            try {
                return ChatFixtures.functionTool(
                        AgentPlanDeclareToolFieldTest.class,
                        "calculate",
                        double.class,
                        double.class,
                        String.class);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        private static Tool createWeatherTool() {
            try {
                return ChatFixtures.functionTool(
                        AgentPlanDeclareToolFieldTest.class,
                        "getWeather",
                        String.class,
                        String.class);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    @BeforeEach
    void setup() throws Exception {
        agentPlan = new AgentPlan(new TestAgent());
    }

    /** Resolves a resource directly from its provider, bypassing ResourceCache. */
    private Resource resolveResource(String name, ResourceType type) throws Exception {
        return agentPlan
                .getResourceProviders()
                .get(type)
                .get(name)
                .provide(
                        TestResourceContexts.fromGetResource(
                                (n, t) -> {
                                    throw new UnsupportedOperationException(
                                            "No dependencies expected");
                                }));
    }

    @Test
    void fieldAndProgrammaticRegistrationKeepIndependentNames() throws Exception {
        TestAgent agent = new TestAgent();
        agent.addResource("arithmetic", ResourceType.TOOL, agent.calculator);
        agentPlan = new AgentPlan(agent);

        assertEquals(
                "calculator", ((Tool) resolveResource("calculator", ResourceType.TOOL)).getName());
        assertEquals(
                "arithmetic", ((Tool) resolveResource("arithmetic", ResourceType.TOOL)).getName());
        assertEquals("calculate", agent.calculator.getName());
    }

    @Test
    @DisplayName("Extract FunctionTool resources into providers")
    void extractTools() {
        Map<ResourceType, Map<String, ResourceProvider>> providers =
                agentPlan.getResourceProviders();
        assertTrue(providers.containsKey(ResourceType.TOOL));
        Map<String, ?> toolProviders = providers.get(ResourceType.TOOL);
        assertTrue(toolProviders.containsKey("calculator"));
        assertTrue(toolProviders.containsKey("weather"));
    }

    @Test
    @DisplayName("Retrieve FunctionTool and call with parameters")
    void callCalculator() throws Exception {
        Tool tool = (Tool) resolveResource("calculator", ResourceType.TOOL);
        assertInstanceOf(FunctionTool.class, tool);
        ToolResponse r =
                tool.call(
                        new ToolParameters(
                                new HashMap<>(
                                        Map.of(
                                                "a", 15.0,
                                                "b", 3.0,
                                                "operation", "multiply"))));
        assertTrue(r.isSuccess());
        assertEquals("45.0", r.getText());
    }

    @Test
    @DisplayName("Call weather FunctionTool")
    void callWeather() throws Exception {
        Tool tool = (Tool) resolveResource("weather", ResourceType.TOOL);
        assertInstanceOf(FunctionTool.class, tool);
        ToolResponse r =
                tool.call(
                        new ToolParameters(
                                new HashMap<>(
                                        Map.of(
                                                "location", "London",
                                                "units", "fahrenheit"))));
        assertTrue(r.isSuccess());
        assertTrue(r.getText().contains("London"));
        assertTrue(r.getText().contains("72.0°F"));
    }

    @Test
    @DisplayName("FunctionTool metadata and schema")
    void metadataSchema() throws Exception {
        FunctionTool tool = (FunctionTool) resolveResource("calculator", ResourceType.TOOL);
        ToolMetadata md = tool.getMetadata();
        assertEquals("calculator", md.getName());
        assertEquals("Performs basic arithmetic operations", md.getDescription());
        assertNotNull(md.getInputSchema());
        String json = md.getInputSchema();
        assertTrue(json.contains("\"a\""));
        assertTrue(json.contains("\"b\""));
        assertTrue(json.contains("\"operation\""));
    }

    @Test
    @DisplayName("FunctionTool error cases")
    void calculatorErrors() throws Exception {
        Tool tool = (Tool) resolveResource("calculator", ResourceType.TOOL);
        ToolResponse r =
                tool.call(
                        new ToolParameters(
                                new HashMap<>(
                                        Map.of(
                                                "a", 10.0,
                                                "b", 0.0,
                                                "operation", "divide"))));
        assertFalse(r.isSuccess());

        r =
                tool.call(
                        new ToolParameters(
                                new HashMap<>(
                                        Map.of(
                                                "a", 1.0,
                                                "b", 1.0,
                                                "operation", "noop"))));
        assertFalse(r.isSuccess());
    }
}
