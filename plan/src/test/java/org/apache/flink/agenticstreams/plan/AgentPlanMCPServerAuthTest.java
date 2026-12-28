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
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.flink.agenticstreams.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.integrations.mcp.MCPServer;
import org.apache.flink.agenticstreams.integrations.mcp.auth.BearerTokenAuth;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnJre;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** YAML MCP auth survives the AgentPlan JSON round trip into the provider-created server. */
@DisabledOnJre(JRE.JAVA_11)
class AgentPlanMCPServerAuthTest {

    @Test
    void bearerAuthLoadedFromYamlReachesTheProviderCreatedServer(@TempDir Path tmp)
            throws Exception {
        Path file = tmp.resolve("mcp-auth.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    mcp_servers:\n"
                        + "      - name: secured\n"
                        + "        clazz: mcp\n"
                        + "        type: java\n"
                        + "        endpoint: http://127.0.0.1:8000/mcp\n"
                        + "        auth:\n"
                        + "          authType: bearer\n"
                        + "          token: example-token\n");
        Agent agent = YamlLoader.buildAgents(file).getAgents().get("a");
        AgentPlan plan = new AgentPlan(agent);
        ObjectMapper mapper = JacksonMapperFactory.builder().build();
        AgentPlan restored = mapper.readValue(mapper.writeValueAsString(plan), AgentPlan.class);

        ResourceProvider provider =
                restored.getResourceProviders().get(ResourceType.MCP_SERVER).get("secured");
        MCPServer server =
                (MCPServer)
                        provider.provide(
                                TestResourceContexts.fromGetResource(
                                        (name, type) -> {
                                            throw new UnsupportedOperationException(
                                                    "No dependencies expected");
                                        }));

        // Creating the server does not contact the endpoint.
        assertThat(server.getAuth()).isEqualTo(new BearerTokenAuth("example-token"));
        server.close();
    }
}
