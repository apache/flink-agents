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

package org.apache.flink.agenticstreams.plan.compatibility;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.annotation.Tool;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.ToolParameterSource;
import org.apache.flink.agenticstreams.plan.AgentPlan;

import java.io.BufferedWriter;
import java.io.FileWriter;

/**
 * Utils for generating agent plan json.
 *
 * <p>The agent plan json will be checked by
 * flink-agents/python/flink_agentic_streams/plan/tests/compatibility/create_python_agent_plan_from_json.py,
 * correspond modification should be applied to it when modify this file.
 */
public class GenerateAgentPlanJson {
    private static class MyEvent extends Event {
        public static final String EVENT_TYPE = "MyEvent";

        public MyEvent() {
            super(EVENT_TYPE);
        }
    }

    /** Agent class for generating java agent plan json. */
    public static class JavaAgentPlanCompatibilityTestAgent extends Agent {

        @Action(EventType.InputEvent)
        public void firstAction(Event event, RunnerContext context) {
            // Test action implementation
        }

        @Action({EventType.InputEvent, MyEvent.EVENT_TYPE})
        public void secondAction(Event event, RunnerContext context) {
            // Test action implementation
        }

        @Tool
        public static int add(
                @ToolParam(name = "a", description = "The first operand") int a,
                @ToolParam(name = "b", description = "The second operand") int b,
                @ToolParam(
                                name = "tenant_id",
                                injected = true,
                                source = ToolParameterSource.CONFIG,
                                key = "tenant.id")
                        String tenantId) {
            return a + b;
        }
    }

    /** Generate agent plan json. */
    public static void main(String[] args) throws Exception {
        String jsonPath = args[0];

        Agent agent = new JavaAgentPlanCompatibilityTestAgent();
        agent.addResource(
                "python_chat",
                ResourceType.CHAT_MODEL,
                PythonResourceDescriptor.Builder.newBuilder("custom.models.Chat")
                        .addInitialArgument("model", "test")
                        .build());
        agent.addResource(
                "java_chat",
                ResourceType.CHAT_MODEL,
                ResourceDescriptor.Builder.newBuilder("custom.models.Chat")
                        .addInitialArgument("model", "test")
                        .build());
        AgentPlan agentPlan = new AgentPlan(agent);

        // Serialize the agent plan to JSON
        String json = new ObjectMapper().writeValueAsString(agentPlan);
        BufferedWriter writer = new BufferedWriter(new FileWriter(jsonPath));
        writer.write(json);
        writer.close();
    }
}
