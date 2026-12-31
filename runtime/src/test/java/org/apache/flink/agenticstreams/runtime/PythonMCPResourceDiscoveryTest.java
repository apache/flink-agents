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

import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.resource.python.PythonMCPPrompt;
import org.apache.flink.agenticstreams.plan.resource.python.PythonMCPServer;
import org.apache.flink.agenticstreams.plan.resource.python.PythonMCPTool;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agenticstreams.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.runtime.JavaMCPResourceDiscoveryTest.FakeMCPServer;
import org.apache.flink.agenticstreams.runtime.JavaMCPResourceDiscoveryTest.FakeMCPTool;
import org.apache.flink.agenticstreams.runtime.JavaMCPResourceDiscoveryTest.StubJavaResourceProvider;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonActionExecutor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.api.resource.ResourceType.MCP_SERVER;
import static org.apache.flink.agenticstreams.api.resource.ResourceType.PROMPT;
import static org.apache.flink.agenticstreams.api.resource.ResourceType.TOOL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PythonMCPResourceDiscoveryTest {

    @Test
    void mcpOnlyChildInitializesPythonAndExposesToolsToJavaBeforeActions() throws Exception {
        PythonResourceProvider provider = mock(PythonResourceProvider.class);
        PythonMCPServer server = mock(PythonMCPServer.class);
        PythonMCPTool tool = mock(PythonMCPTool.class);
        PythonMCPPrompt prompt = mock(PythonMCPPrompt.class);
        PythonActionExecutor executor = mock(PythonActionExecutor.class);
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        Map<ResourceType, Map<String, ResourceProvider>> providers =
                Map.of(MCP_SERVER, Map.of("remote", provider));
        when(provider.getName()).thenReturn("remote");
        when(provider.provide(any(), same(adapter))).thenReturn(server);
        when(server.listTools("remote")).thenReturn(List.of(tool));
        when(server.listPrompts("remote")).thenReturn(List.of(prompt));
        when(tool.getName()).thenReturn("lookup");
        when(prompt.getName()).thenReturn("ask");
        try (ResourceCache parent = new ResourceCache(Map.of());
                ResourceCache child =
                        new ResourceCache(
                                providers,
                                List.of(),
                                getClass().getClassLoader(),
                                parent,
                                "child-scope")) {
            parent.setPythonActionExecutor(executor);
            when(executor.initializeResourceScope(
                            "child-scope", "child-plan-json", child.getResourceContext()))
                    .thenReturn(adapter);
            child.initializeResourceScope("child-plan-json");
            verify(executor)
                    .initializeResourceScope(
                            "child-scope", "child-plan-json", child.getResourceContext());
            assertThat(child.getResource("lookup", TOOL)).isSameAs(tool);
            assertThat(child.getResource("ask", PROMPT)).isSameAs(prompt);
        }
        verify(server).close();
    }

    @Test
    void cannotOverwriteAnAlreadyDiscoveredJavaTool() throws Exception {
        PythonResourceProvider provider = mock(PythonResourceProvider.class);
        PythonMCPServer server = mock(PythonMCPServer.class);
        PythonMCPTool tool = mock(PythonMCPTool.class);
        Map<ResourceType, Map<String, ResourceProvider>> providers =
                Map.of(
                        MCP_SERVER,
                        Map.of(
                                "remote",
                                provider,
                                "local",
                                new StubJavaResourceProvider(
                                        "local",
                                        new FakeMCPServer(
                                                List.of(new FakeMCPTool("lookup")),
                                                List.of(),
                                                false))));
        try (ResourceCache cache = new ResourceCache(providers)) {
            when(provider.getName()).thenReturn("remote");
            when(provider.provide(any(), any())).thenReturn(server);
            when(server.listTools("remote")).thenReturn(List.of(tool));
            when(tool.getName()).thenReturn("lookup");
            JavaMCPResourceDiscovery.discoverJavaMCPResources(providers, cache);
            Resource existing = cache.getResource("lookup", TOOL);

            assertThatThrownBy(
                            () ->
                                    PythonMCPResourceDiscovery.discoverPythonMCPResources(
                                            providers, cache))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Duplicate tool name 'lookup'")
                    .hasMessageContaining("MCP server 'local'")
                    .hasMessageContaining("MCP server 'remote'");
            assertThat(cache.getResource("lookup", TOOL)).isSameAs(existing);
        }
        verify(server).close();
    }

    @Test
    void rejectsReservedToolNamesAcrossThePythonBridge() throws Exception {
        PythonResourceProvider provider = mock(PythonResourceProvider.class);
        PythonMCPServer server = mock(PythonMCPServer.class);
        PythonMCPTool tool = mock(PythonMCPTool.class);
        Map<ResourceType, Map<String, ResourceProvider>> providers =
                Map.of(MCP_SERVER, Map.of("remote", provider));
        when(provider.getName()).thenReturn("remote");
        when(provider.provide(any(), any())).thenReturn(server);
        when(server.listTools("remote")).thenReturn(List.of(tool));
        when(tool.getName()).thenReturn("_subagent_child");
        try (ResourceCache cache = new ResourceCache(providers)) {
            assertThatThrownBy(
                            () ->
                                    PythonMCPResourceDiscovery.discoverPythonMCPResources(
                                            providers, cache))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reserved prefix '_subagent_'");
        }
    }

    @Test
    void cachesServerAndDiscoveredResourcesForNormalShutdown() throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PythonResourceProvider serverProvider = mock(PythonResourceProvider.class);
        PythonMCPServer server = mock(PythonMCPServer.class);
        PythonMCPTool tool = mock(PythonMCPTool.class);
        PythonMCPPrompt prompt = mock(PythonMCPPrompt.class);
        Map<ResourceType, Map<String, ResourceProvider>> providers =
                Map.of(MCP_SERVER, Map.of("server", serverProvider));
        ResourceCache cache = new ResourceCache(providers);
        cache.bindPythonResourceAdapter(adapter);

        when(serverProvider.getName()).thenReturn("server");
        when(serverProvider.provide(any(), same(adapter))).thenReturn(server);
        when(server.listTools("server")).thenReturn(List.of(tool));
        when(server.listPrompts("server")).thenReturn(List.of(prompt));
        when(tool.getName()).thenReturn("tool");
        when(prompt.getName()).thenReturn("prompt");

        PythonMCPResourceDiscovery.discoverPythonMCPResources(providers, cache);

        assertThat(cache.getResource("server", MCP_SERVER)).isSameAs(server);
        assertThat(cache.getResource("tool", TOOL)).isSameAs(tool);
        assertThat(cache.getResource("prompt", PROMPT)).isSameAs(prompt);

        cache.close();

        verify(server).close();
        verify(tool).close();
        verify(prompt).close();
        verify(adapter).close();
    }
}
