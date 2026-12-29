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

package org.apache.flink.agenticstreams.runtime;

import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.apache.flink.agenticstreams.api.resource.ResourceType.MCP_SERVER;
import static org.apache.flink.agenticstreams.api.resource.ResourceType.PROMPT;
import static org.apache.flink.agenticstreams.api.resource.ResourceType.TOOL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Near-end-to-end test for a Java MCP server declared in YAML: YAML declaration {@code ->} {@link
 * YamlLoader} {@code ->} {@link AgentPlan} {@code ->} {@link JavaMCPResourceDiscovery} {@code ->}
 * {@link ResourceCache}.
 *
 * <p>The custom-server scenario uses a self-contained fake server declared by its fully-qualified
 * name, so the whole chain runs without the MCP SDK or a live endpoint. The default-alias scenario
 * stops at the plan (which names the built-in implementation) and only asserts that the named class
 * is loadable, since connecting the built-in server needs a real endpoint.
 */
public class YamlJavaMCPServerDiscoveryTest {

    @Test
    void yamlCustomJavaMCPServerIsDiscoveredIntoResourceCache(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("mcp-near-e2e.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    mcp_servers:\n"
                        + "      - name: fake\n"
                        + "        clazz: "
                        + FakeYamlMCPServer.class.getName()
                        + "\n"
                        + "        type: java\n"
                        + "        endpoint: http://127.0.0.1:8000/mcp\n");

        Agent agent = YamlLoader.buildAgents(file).getAgents().get("a");
        AgentPlan plan = new AgentPlan(agent);

        // The custom fully-qualified implementation passes through the plan unchanged.
        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.MCP_SERVER).get("fake");
        assertThat(provider).isInstanceOf(JavaResourceProvider.class);
        assertThat(((JavaResourceProvider) provider).getDescriptor().getClazz())
                .isEqualTo(FakeYamlMCPServer.class.getName());

        ResourceCache cache = new ResourceCache(plan.getResourceProviders());
        JavaMCPResourceDiscovery.discoverJavaMCPResources(plan.getResourceProviders(), cache);

        Resource tool = cache.getResource("yaml_fake_tool", TOOL);
        assertThat(tool).isInstanceOf(FakeYamlMCPServer.DiscoveredTool.class);
        assertThat(((FakeYamlMCPServer.DiscoveredTool) tool).getMcpServerName()).isEqualTo("fake");
        // A custom tool with a same-named getter does not implement the provider interface.
        assertThat(cache.mcpServerForTool("yaml_fake_tool")).isNull();
        assertThat(cache.getResource("yaml_fake_prompt", PROMPT))
                .isInstanceOf(FakeYamlMCPServer.DiscoveredPrompt.class);

        // The server itself is cached and closed with the cache.
        Resource server = cache.getResource("fake", MCP_SERVER);
        assertThat(server).isInstanceOf(FakeYamlMCPServer.class);
        assertThat(((FakeYamlMCPServer) server).isClosed()).isFalse();
        cache.close();
        assertThat(((FakeYamlMCPServer) server).isClosed()).isTrue();
    }

    @Test
    void yamlBundledJavaMCPServerRejectedAtPlanBuildBelowJava17(@TempDir Path tmp)
            throws Exception {
        assumeTrue(
                Runtime.version().feature() < 17,
                "this test verifies the plan-build fail-fast on a JDK 11 entry point");
        Path file = tmp.resolve("mcp-java.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    mcp_servers:\n"
                        + "      - name: bundled\n"
                        + "        clazz: mcp\n"
                        + "        type: java\n"
                        + "        endpoint: http://127.0.0.1:8000/mcp\n");

        Agent agent = YamlLoader.buildAgents(file).getAgents().get("a");

        // A Java entry point building the plan below JDK 17 fails fast. The Python-built plan
        // bypasses this constructor path; that scenario is guarded at discovery time instead
        // (see JavaMCPResourceDiscoveryJdkTest).
        assertThatThrownBy(() -> new AgentPlan(agent))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("Java version is less than 17");
    }

    @Test
    void yamlDefaultJavaMCPAliasNamesLoadableBundledClass(@TempDir Path tmp) throws Exception {
        assumeTrue(
                Runtime.version().feature() >= 17, "the bundled Java MCP server requires JDK 17+");
        Path file = tmp.resolve("mcp-default-alias.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    mcp_servers:\n"
                        + "      - name: bundled\n"
                        + "        clazz: mcp\n"
                        + "        type: java\n"
                        + "        endpoint: http://127.0.0.1:8000/mcp\n");

        Agent agent = YamlLoader.buildAgents(file).getAgents().get("a");
        AgentPlan plan = new AgentPlan(agent);

        // The plan names the built-in implementation for the `mcp` alias.
        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.MCP_SERVER).get("bundled");
        assertThat(provider).isInstanceOf(JavaResourceProvider.class);
        assertThat(((JavaResourceProvider) provider).getDescriptor().getClazz())
                .isEqualTo("org.apache.flink.agenticstreams.integrations.mcp.MCPServer");

        // The named class must resolve on the classpath of the app that runs the plan.
        Class<?> bundled =
                Class.forName(
                        "org.apache.flink.agenticstreams.integrations.mcp.MCPServer",
                        false,
                        Thread.currentThread().getContextClassLoader());
        assertThat(Resource.class).isAssignableFrom(bundled);
    }
}
