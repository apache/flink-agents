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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Tool;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.tools.ToolParameterInjection;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FunctionToolPlanTest {

    // Java static tool method
    public static double calc(
            @ToolParam(name = "a") double a,
            @ToolParam(name = "b") double b,
            @ToolParam(name = "operation") String op) {
        switch (op.toLowerCase()) {
            case "add":
                return a + b;
            case "sub":
                return a - b;
            case "mul":
                return a * b;
            case "div":
                if (b == 0) throw new IllegalArgumentException("Division by zero");
                return a / b;
            default:
                throw new IllegalArgumentException("Unknown operation: " + op);
        }
    }

    public static String queryOrder(
            @ToolParam(name = "order_id") String orderId,
            @ToolParam(name = "tenant_id", injected = true) String tenantId) {
        return tenantId + ":" + orderId;
    }

    private static FunctionTool calculator() throws Exception {
        return ChatFixtures.functionTool(
                FunctionToolPlanTest.class, "calc", double.class, double.class, String.class);
    }

    static class TestAgent extends Agent {
        @Tool private final FunctionTool javaTool = calculator();

        @Tool
        private final FunctionTool pyTool =
                FunctionTool.forResource("py_tool", new PythonFunction("mod", "qual"), Map.of());

        TestAgent() throws Exception {}
    }

    @Test
    @DisplayName("FunctionTool via AgentPlan: JavaFunction success, PythonFunction error")
    void functionToolAgentPlan() throws Exception {
        AgentPlan plan = new AgentPlan(new TestAgent());

        FunctionTool javaTool =
                (FunctionTool)
                        plan.getResourceProviders()
                                .get(ResourceType.TOOL)
                                .get("javaTool")
                                .provide(
                                        TestResourceContexts.fromGetResource(
                                                (n, t) -> {
                                                    throw new UnsupportedOperationException(
                                                            "No dependencies expected");
                                                }));
        ToolResponse ok =
                javaTool.call(
                        new ToolParameters(
                                new HashMap<>(
                                        Map.of(
                                                "a", 12.0,
                                                "b", 3.0,
                                                "operation", "mul"))));
        assertTrue(ok.isSuccess());
        assertEquals("36.0", ok.getText());

        FunctionTool pyTool =
                (FunctionTool)
                        plan.getResourceProviders()
                                .get(ResourceType.TOOL)
                                .get("pyTool")
                                .provide(
                                        TestResourceContexts.fromGetResource(
                                                (n, t) -> {
                                                    throw new UnsupportedOperationException(
                                                            "No dependencies expected");
                                                }));
        ToolResponse err = pyTool.call(new ToolParameters(new HashMap<>(Map.of("x", 1))));
        assertFalse(err.isSuccess());
    }

    @Test
    @DisplayName("FunctionTool maps @ToolParam by name")
    void javaFunctionMapping() throws Exception {
        FunctionTool tool = calculator();
        ToolResponse ok =
                tool.call(
                        new ToolParameters(
                                new HashMap<>(Map.of("a", 10, "b", 2.5, "operation", "div"))));
        assertTrue(ok.isSuccess());
        assertEquals("4.0", ok.getText());
    }

    @Test
    @DisplayName("FunctionTool reports user exception message from Java function")
    void javaFunctionToolReportsUserExceptionMessage() throws Exception {
        FunctionTool tool = calculator();

        ToolResponse error =
                tool.call(
                        new ToolParameters(
                                new HashMap<>(Map.of("a", 10, "b", 0, "operation", "div"))));

        assertFalse(error.isSuccess());
        assertEquals("Division by zero", error.getError());
    }

    @Test
    @DisplayName("Injected @ToolParam is hidden from metadata schema")
    void injectedToolParamHiddenFromMetadata() throws Exception {
        FunctionTool tool =
                ChatFixtures.functionTool(
                        FunctionToolPlanTest.class, "queryOrder", String.class, String.class);

        JsonNode schema = new ObjectMapper().readTree(tool.getMetadata().getInputSchema());

        assertEquals(
                Map.of("tenant_id", ToolParameterInjection.fromSensoryMemory("tenant_id")),
                tool.getInjectedArgs());
        assertTrue(schema.get("properties").has("order_id"));
        assertFalse(schema.get("properties").has("tenant_id"));
    }
}
