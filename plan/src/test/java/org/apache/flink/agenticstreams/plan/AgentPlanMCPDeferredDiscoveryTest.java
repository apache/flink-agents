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

package org.apache.flink.agenticstreams.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnJre;
import org.junit.jupiter.api.condition.JRE;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Building a plan must not contact a declared Java MCP server: tools and prompts are discovered
 * when the operator starts. The endpoint below refuses connections, so any plan-time connection
 * attempt fails the build.
 */
@DisabledOnJre(JRE.JAVA_11)
class AgentPlanMCPDeferredDiscoveryTest {

    /** Agent whose MCP server cannot be reached. */
    static class UnreachableMCPAgent extends Agent {

        @org.apache.flink.agenticstreams.api.annotation.MCPServer
        public static ResourceDescriptor unreachableServer() {
            return ResourceDescriptor.Builder.newBuilder(
                            "org.apache.flink.agenticstreams.integrations.mcp.MCPServer")
                    .addInitialArgument("endpoint", "http://127.0.0.1:1/mcp")
                    .addInitialArgument("timeout", Duration.ofSeconds(1))
                    .addInitialArgument("maxRetries", 0)
                    .build();
        }

        @Action(EventType.InputEvent)
        public void process(Event event, RunnerContext ctx) {
            // no-op
        }
    }

    @Test
    void planBuildDoesNotConnectToTheMCPServer() throws Exception {
        AgentPlan plan = new AgentPlan(new UnreachableMCPAgent());

        assertThat(plan.getResourceProviders().get(ResourceType.MCP_SERVER))
                .containsOnlyKeys("unreachableServer");
        assertThat(plan.getResourceProviders()).doesNotContainKeys(ResourceType.TOOL);
        assertThat(plan.getResourceProviders()).doesNotContainKeys(ResourceType.PROMPT);

        assertThat(new ObjectMapper().writeValueAsString(plan))
                .contains("mcp_server", "unreachableServer", "http://127.0.0.1:1/mcp")
                .doesNotContain("java_serializable");
    }
}
