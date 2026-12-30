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

package org.apache.flink.agenticstreams.plan.serializer;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameterInjection;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AgentPlanJsonDeserializerTest {
    @Test
    public void testActionsMustBePresentObjectButMayBeEmpty() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        for (String json :
                List.of("{}", "{\"actions\":null}", "{\"actions\":[]}", "{\"actions\":\"bad\"}")) {
            IOException error =
                    assertThrows(IOException.class, () -> mapper.readValue(json, AgentPlan.class));
            assertTrue(error.getMessage().contains("actions"));
        }

        AgentPlan empty = mapper.readValue("{\"actions\":{}}", AgentPlan.class);
        assertTrue(empty.getActions().isEmpty());
    }

    @Test
    public void testDeserializePythonDecisionResources() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        for (Map.Entry<String, ResourceType> entry :
                Map.of(
                                "decision_model", ResourceType.DECISION_MODEL,
                                "decision_model_connection", ResourceType.DECISION_MODEL_CONNECTION)
                        .entrySet()) {
            Map<String, Object> provider =
                    Map.of(
                            "name",
                            "decision",
                            "type",
                            entry.getKey(),
                            "__resource_provider_type__",
                            "PythonResourceProvider",
                            "descriptor",
                            Map.of(
                                    "language", "python",
                                    "target_module", "example.decisions",
                                    "target_clazz", "DecisionResource",
                                    "arguments", Map.of("model", "test-model")));
            String json =
                    mapper.writeValueAsString(
                            Map.of(
                                    "actions", Map.of(),
                                    "resource_providers",
                                            Map.of(entry.getKey(), Map.of("decision", provider))));

            AgentPlan plan = mapper.readValue(json, AgentPlan.class);
            ResourceProvider restored =
                    plan.getResourceProviders().get(entry.getValue()).get("decision");
            assertInstanceOf(PythonResourceProvider.class, restored);
            assertEquals(entry.getValue(), restored.getType());
            assertTrue(ResourceProvider.isPythonOwned(restored));
            assertEquals(
                    Map.of("model", "test-model"),
                    ((PythonResourceProvider) restored).getDescriptor().getInitialArguments());
        }
    }

    @Test
    public void testDeserialize() throws Exception {
        // Read JSON for an Action with JavaFunction from resource file
        String json = Utils.readJsonFromResource("agent_plans/agent_plan.json");
        AgentPlan agentPlan = new ObjectMapper().readValue(json, AgentPlan.class);
        assertEquals(2, agentPlan.getActions().size());

        // Check the first action
        assertTrue(agentPlan.getActions().containsKey("first_action"));
        Action firstAction = agentPlan.getActions().get("first_action");
        assertInstanceOf(JavaFunction.class, firstAction.getExec());
        assertEquals(List.of(InputEvent.EVENT_TYPE), firstAction.getTriggerConditions());

        // Check the second action
        assertTrue(agentPlan.getActions().containsKey("second_action"));
        Action secondAction = agentPlan.getActions().get("second_action");
        assertInstanceOf(JavaFunction.class, secondAction.getExec());
        assertEquals(
                List.of(InputEvent.EVENT_TYPE, MyEvent.EVENT_TYPE),
                secondAction.getTriggerConditions());

        // Check the flink agent config
        Map<String, Object> configData = agentPlan.getConfigData();
        assertEquals(4, configData.keySet().size());
        assertEquals(1, configData.get("key1"));
        assertEquals(1.5, configData.get("key2"));
        assertEquals(true, configData.get("key3"));
        assertEquals("v1", configData.get("key4"));
    }

    @Test
    public void testInvalidConditionIsJsonMappingError() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode plan = mapper.readTree(Utils.readJsonFromResource("agent_plans/agent_plan.json"));
        ((ArrayNode) plan.get("actions").get("first_action").get("trigger_conditions"))
                .removeAll()
                .add("type ==");

        JsonMappingException error =
                assertThrows(
                        JsonMappingException.class,
                        () -> mapper.readValue(mapper.writeValueAsString(plan), AgentPlan.class));

        assertInstanceOf(IllegalArgumentException.class, error.getCause());
        assertTrue(error.getOriginalMessage().contains("trigger condition #1"));
        assertTrue(error.getOriginalMessage().contains("action 'first_action'"));
        assertTrue(error.getOriginalMessage().contains("\"type ==\""));
    }

    @Test
    public void testDeserializeToolWithInjectedArgs() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        FunctionTool originalTool =
                FunctionTool.fromSerialized(
                        new ToolMetadata("query_order", "Query order.", "{}"),
                        new JavaFunction(
                                AgentPlanJsonDeserializerTest.class,
                                "queryOrder",
                                new Class<?>[] {String.class}),
                        Map.of(
                                "tenant_id",
                                ToolParameterInjection.fromSensoryMemory("request.tenant_id")));

        String json =
                mapper.writeValueAsString(
                        Map.of(
                                "actions",
                                Map.of(),
                                "resource_providers",
                                Map.of(
                                        "tool",
                                        Map.of(
                                                "query_order",
                                                Map.of(
                                                        "name",
                                                        "query_order",
                                                        "type",
                                                        "tool",
                                                        "module",
                                                        FunctionTool.class.getPackageName(),
                                                        "clazz",
                                                        FunctionTool.class.getName(),
                                                        "serializedResource",
                                                        mapper.writeValueAsString(originalTool),
                                                        "__resource_provider_type__",
                                                        "JavaSerializableResourceProvider")))));

        AgentPlan agentPlan = mapper.readValue(json, AgentPlan.class);

        ResourceProvider provider =
                agentPlan.getResourceProviders().get(ResourceType.TOOL).get("query_order");
        FunctionTool deserializedTool =
                (FunctionTool)
                        provider.provide(TestResourceContexts.fromGetResource((n, t) -> null));
        assertEquals("query_order", deserializedTool.getName());
        assertEquals("Query order.", deserializedTool.getDescription());
        assertEquals(
                Map.of("tenant_id", ToolParameterInjection.fromSensoryMemory("request.tenant_id")),
                deserializedTool.getInjectedArgs());
    }

    public static String queryOrder(
            @org.apache.flink.agenticstreams.api.annotation.ToolParam(name = "tenant_id")
                    String tenantId) {
        return tenantId;
    }

    private static class MyEvent extends Event {
        public static final String EVENT_TYPE = "MyEvent";

        public MyEvent() {
            super(EVENT_TYPE);
        }
    }

    private static class MyAction extends Action {

        public static void doNothing(Event event, RunnerContext context) {
            // No operation
        }

        public MyAction() throws Exception {
            super(
                    "MyAction",
                    new JavaFunction(
                            MyAction.class.getName(),
                            "doNothing",
                            new Class[] {Event.class, RunnerContext.class}),
                    List.of(InputEvent.EVENT_TYPE, MyEvent.EVENT_TYPE));
        }
    }
}
