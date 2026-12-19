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

package org.apache.flink.agents.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.EventType;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.Action;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.integrations.mcp.MCPPrompt;
import org.apache.flink.agents.integrations.mcp.MCPServer;
import org.apache.flink.agents.integrations.mcp.MCPTool;
import org.apache.flink.agents.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.DisabledOnJre;
import org.junit.jupiter.api.condition.JRE;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests for MCP server integration with AgentPlan.
 *
 * <p>Verifies that MCP servers are registered in the agent plan at compile time, while tool and
 * prompt discovery is deferred to operator startup (runtime). Tool/prompt retrieval tests
 * instantiate the MCPServer directly from the plan's provider to simulate what {@code
 * JavaMCPResourceDiscovery} does at runtime.
 *
 * <p>Uses the Python MCP server from python/flink_agents/integrations/mcp/tests/mcp_server.py.
 */
class AgentPlanDeclareMCPServerTest {

    private static Process pythonMcpServerProcess;
    private static final String MCP_SERVER_SCRIPT =
            "python/flink_agents/integrations/mcp/tests/mcp_server.py";
    private static final String MCP_ENDPOINT = "http://127.0.0.1:8000/mcp";

    private AgentPlan agentPlan;

    /** Test agent with MCP server annotation. */
    static class TestMCPAgent extends Agent {

        @org.apache.flink.agents.api.annotation.MCPServer
        public static ResourceDescriptor testMcpServer() {
            return ResourceDescriptor.Builder.newBuilder(
                            "org.apache.flink.agents.integrations.mcp.MCPServer")
                    .addInitialArgument("endpoint", MCP_ENDPOINT)
                    .addInitialArgument("timeout", Duration.ofSeconds(30))
                    .build();
        }

        @Action(EventType.InputEvent)
        public void process(Event event, RunnerContext ctx) {
            // no-op
        }
    }

    @BeforeAll
    static void beforeAll() throws Exception {
        // Get the project root directory
        File projectRoot = new File(System.getProperty("user.dir")).getParentFile();

        // Try to find Python executable (prefer venv if available)
        String pythonExecutable = findPythonExecutable(projectRoot);

        // Check if Python 3 is available
        boolean pythonAvailable = false;
        try {
            Process pythonCheck = new ProcessBuilder(pythonExecutable, "--version").start();
            pythonCheck.waitFor(5, TimeUnit.SECONDS);
            pythonAvailable = pythonCheck.exitValue() == 0;
        } catch (Exception e) {
            System.err.println("Python3 not available: " + e.getMessage());
        }

        assumeTrue(
                pythonAvailable,
                "python3 is not available or not in PATH. Skipping MCP server tests.");

        File mcpServerScript = new File(projectRoot, MCP_SERVER_SCRIPT);

        assumeTrue(
                mcpServerScript.exists(),
                "MCP server script not found at: " + mcpServerScript.getAbsolutePath());

        // Start Python MCP server process
        ProcessBuilder pb =
                new ProcessBuilder(pythonExecutable, mcpServerScript.getAbsolutePath())
                        .redirectErrorStream(true);
        pythonMcpServerProcess = pb.start();

        // Wait for server to be ready with health check
        boolean serverReady = false;
        int maxRetries = 30; // 30 seconds max
        for (int i = 0; i < maxRetries; i++) {
            if (isServerReady(MCP_ENDPOINT)) {
                serverReady = true;
                break;
            }
            Thread.sleep(1000);
        }

        if (!serverReady && pythonMcpServerProcess != null) {
            pythonMcpServerProcess.destroy();
        }

        assumeTrue(
                serverReady,
                "MCP server did not start within 30 seconds. "
                        + "Check that Python dependencies (mcp, dotenv) are installed.");
    }

    /**
     * Find the Python executable. Prefers venv python if available, otherwise uses system python3.
     *
     * @param projectRoot The project root directory
     * @return Path to python executable
     */
    private static String findPythonExecutable(File projectRoot) {
        // Try to find venv python first (used in CI and when building locally)
        File venvPython = new File(projectRoot, "python/.venv/bin/python3");
        if (venvPython.exists() && venvPython.canExecute()) {
            return venvPython.getAbsolutePath();
        }

        // Fallback to system python3
        return "python3";
    }

    /**
     * Check if the MCP server is ready by attempting to connect to the endpoint.
     *
     * @param endpoint The MCP server endpoint
     * @return true if server is ready, false otherwise
     */
    private static boolean isServerReady(String endpoint) {
        try {
            URL url = new URL(endpoint);
            // noinspection StartSSRFNetHookCheckingInspection
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            int responseCode = connection.getResponseCode();
            // MCP server might return 404 or other codes, we just want to know it's responding
            return responseCode > 0;
        } catch (Exception e) {
            // Server not ready yet
            return false;
        }
    }

    @BeforeEach
    void setup() throws Exception {
        agentPlan = new AgentPlan(new TestMCPAgent());
    }

    /**
     * Returns an MCPServer instantiated from the plan's provider, simulating what
     * JavaMCPResourceDiscovery does at operator startup.
     */
    private MCPServer instantiateMCPServer() throws Exception {
        ResourceProvider provider =
                agentPlan.getResourceProviders().get(ResourceType.MCP_SERVER).get("testMcpServer");
        return (MCPServer)
                provider.provide(
                        TestResourceContexts.fromGetResource(
                                (n, t) -> {
                                    throw new UnsupportedOperationException(
                                            "No dependencies expected");
                                }));
    }

    private MCPTool findTool(MCPServer server, String name) {
        for (MCPTool t : server.listTools()) {
            if (name.equals(t.getName())) {
                return t;
            }
        }
        return null;
    }

    @AfterAll
    static void afterAll() {
        if (pythonMcpServerProcess != null) {
            pythonMcpServerProcess.destroy();
            try {
                pythonMcpServerProcess.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Retrieve MCP tool at runtime - add tool")
    void retrieveMCPToolAdd() throws Exception {
        MCPServer server = instantiateMCPServer();
        try {
            MCPTool tool = findTool(server, "add");
            assertNotNull(tool, "add tool should be discoverable from MCPServer");
            assertEquals("add", tool.getName());
            ToolMetadata metadata = tool.getMetadata();
            assertEquals("add", metadata.getName());
            assertTrue(
                    metadata.getDescription()
                            .startsWith("Get the detailed information of a specified IP address."));
            var properties =
                    new ObjectMapper().readTree(metadata.getInputSchema()).path("properties");
            assertTrue(properties.has("a"));
            assertTrue(properties.has("b"));
        } finally {
            server.close();
        }
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Call MCP tool at runtime - image_with_caption returns text, image and text")
    void callMCPToolImageWithCaption() throws Exception {
        MCPServer server = instantiateMCPServer();
        try {
            MCPTool tool = findTool(server, "image_with_caption");
            assertNotNull(tool, "image_with_caption tool should be discoverable from MCPServer");
            ToolResponse response = tool.call(new ToolParameters(Map.of()));
            assertTrue(response.isSuccess());
            assertEquals(
                    List.of(
                            new TextBlock("Before the image."),
                            ImageBlock.fromBase64("image/png", "iVBORw0KGgo="),
                            new TextBlock("After the image.")),
                    response.getBlocks());
        } finally {
            server.close();
        }
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Retrieve MCP prompt at runtime - ask_sum")
    void retrieveMCPPromptAskSum() throws Exception {
        MCPServer server = instantiateMCPServer();
        try {
            MCPPrompt prompt = null;
            for (MCPPrompt p : server.listPrompts()) {
                if ("ask_sum".equals(p.getName())) {
                    prompt = p;
                    break;
                }
            }
            assertNotNull(prompt, "ask_sum prompt should be discoverable from MCPServer");
            assertInstanceOf(MCPPrompt.class, prompt);
            assertEquals("ask_sum", prompt.getName());
            assertEquals("Prompt of add tool.", prompt.getDescription());
            Map<String, MCPPrompt.PromptArgument> args = prompt.getPromptArguments();
            assertTrue(args.containsKey("a"), "Should have 'a' argument");
            assertTrue(args.containsKey("b"), "Should have 'b' argument");
        } finally {
            server.close();
        }
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Renaming an MCP declaration keeps its arguments")
    void renamingAnMCPDeclarationKeepsItsArguments() {
        JavaResourceProvider provider =
                (JavaResourceProvider)
                        agentPlan
                                .getResourceProviders()
                                .get(ResourceType.MCP_SERVER)
                                .get("testMcpServer");

        // The rename builds a fresh descriptor, so the endpoint and timeout the
        // annotation declared have to be carried over explicitly.
        Map<String, Object> arguments = provider.getDescriptor().getInitialArguments();
        assertEquals(MCP_ENDPOINT, arguments.get("endpoint"));
        assertTrue(arguments.containsKey("timeout"));
    }

    @Test
    @DisplayName("A Python MCP declaration without arguments builds an empty map")
    void nullArgumentsOfAPythonDeclarationBuildAnEmptyMap() throws Exception {
        AgentPlan plan = new AgentPlan(new NullArgumentsPythonMCPAgent());

        PythonResourceProvider provider =
                (PythonResourceProvider)
                        plan.getResourceProviders()
                                .get(ResourceType.MCP_SERVER)
                                .get("pythonMCPServerWithoutArguments");

        assertNotNull(provider);
        // PythonResourceDescriptor.Builder always builds a map, so this rename is
        // the one place where a declaration without arguments gains an empty one.
        assertTrue(provider.getDescriptor().getInitialArguments().isEmpty());
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("A Java MCP declaration without arguments keeps the absent map")
    void nullArgumentsOfAJavaDeclarationStayAbsent() throws Exception {
        AgentPlan plan = new AgentPlan(new NullArgumentsJavaMCPAgent());

        JavaResourceProvider provider =
                (JavaResourceProvider)
                        plan.getResourceProviders()
                                .get(ResourceType.MCP_SERVER)
                                .get("javaMCPServerWithoutArguments");

        assertNotNull(provider);
        // The declaration said "no argument map", and the rename keeps that: the
        // descriptor distinguishes an absent map from an empty one.
        assertNull(provider.getDescriptor().getInitialArguments());
    }

    /** Declares the built-in Python server without an argument map at all. */
    static class NullArgumentsPythonMCPAgent extends Agent {

        @org.apache.flink.agents.api.annotation.MCPServer(lang = "python")
        public static ResourceDescriptor pythonMCPServerWithoutArguments() {
            return new ResourceDescriptor("", "flink_agents.integrations.mcp.mcp.MCPServer", null);
        }

        @Action(EventType.InputEvent)
        public void process(Event event, RunnerContext ctx) {
            // no-op
        }
    }

    /** Declares the built-in Java server without an argument map at all. */
    static class NullArgumentsJavaMCPAgent extends Agent {

        @org.apache.flink.agents.api.annotation.MCPServer(lang = "java")
        public static ResourceDescriptor javaMCPServerWithoutArguments() {
            return new ResourceDescriptor(
                    "", "org.apache.flink.agents.integrations.mcp.MCPServer", null);
        }

        @Action(EventType.InputEvent)
        public void process(Event event, RunnerContext ctx) {
            // no-op
        }
    }
}
