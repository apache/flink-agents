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
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.flink.agents.resource.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.ToolParam;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.PythonResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.Skills;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.apache.flink.agents.integrations.chatmodels.openai.OpenAICompletionsSetup;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.resource.python.PythonTool;
import org.apache.flink.agents.plan.tools.FunctionTool;
import org.apache.flink.agents.runtime.PythonMCPResourceDiscovery;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.python.utils.PythonResourceAdapterImpl;
import org.apache.flink.util.TemporaryClassLoaderContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests tool and prompt resolution and invocation across the Java/Python bridge. */
public class ToolResponseBridgeTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private PythonInterpreter interpreter;
    private PythonInterpreterManager manager;

    @BeforeEach
    void openInterpreter() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agents"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        PythonInterpreterConfig config =
                PythonInterpreterConfig.newBuilder()
                        .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                        .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                        .addPythonPaths(root.resolve("python").toString())
                        .build();
        interpreter = new PythonInterpreter(config);
        manager = new PythonInterpreterManager(interpreter, () -> new PythonInterpreter(config));
        interpreter.exec("from flink_agents.runtime import python_java_utils");
        interpreter.exec("from flink_agents.runtime.tests import tool_response_bridge as bridge");
    }

    @AfterEach
    void closeInterpreter() throws Exception {
        if (manager != null) {
            manager.close();
        }
    }

    private PythonResourceAdapterImpl pythonAdapter(ResourceCache cache) {
        return new PythonResourceAdapterImpl(
                cache.getResourceContext(),
                manager,
                new JavaResourceAdapter(cache.getResourceContext(), getClass().getClassLoader()));
    }

    @Test
    void preservesBlocksAndBinaryMetadataThroughBothBridgeDirections() throws Exception {
        FunctionTool tool =
                FunctionTool.forResource(
                        "media_response",
                        new PythonFunction(
                                "flink_agents.runtime.tests.tool_response_bridge",
                                "media_response"),
                        Map.of());
        tool.setPythonResourceAdapter(new PythonResourceAdapterImpl(null, manager, null));
        ToolResponse response = tool.call(new ToolParameters(Map.of()));
        assertThat(response.isSuccess()).as(response.getError()).isTrue();
        assertThat(response.getText()).isEqualTo("beforeafter");
        assertThat(response.getBlocks())
                .containsExactly(
                        new TextBlock("before"),
                        ImageBlock.fromBytes("image/png", new byte[] {(byte) 0xff, 0}),
                        new TextBlock("after"));
        assertThat((byte[]) response.getMetadata().get("binary")).containsExactly((byte) 0xff, 0);
        assertThat(response.withCall("call", "tool").toResultBlock().getMetadata()).isEmpty();

        JavaResourceAdapter javaAdapter =
                new JavaResourceAdapter(null, getClass().getClassLoader());
        assertThat(
                        interpreter.invoke(
                                "bridge.check_java_response", javaAdapter, getClass().getName()))
                .isEqualTo(true);
    }

    @Test
    void preservesFailedResponseBlocksAndErrorFromPythonTool() {
        FunctionTool tool =
                FunctionTool.forResource(
                        "failed_response",
                        new PythonFunction(
                                "flink_agents.runtime.tests.tool_response_bridge",
                                "failed_response"),
                        Map.of());
        tool.setPythonResourceAdapter(new PythonResourceAdapterImpl(null, manager, null));
        ToolResponse response = tool.call(new ToolParameters(Map.of()));
        assertThat(response.isError()).isTrue();
        assertThat(response.getError()).isEqualTo("diagnostic only");
        assertThat(response.getBlocks()).containsExactly(new TextBlock("model sees this"));
    }

    @Test
    void preservesFailedResponseBlocksAndErrorFromJavaTool() throws Exception {
        JavaResourceAdapter javaAdapter =
                new JavaResourceAdapter(null, getClass().getClassLoader());
        assertThat(
                        interpreter.invoke(
                                "bridge.check_java_failed_response",
                                javaAdapter,
                                getClass().getName()))
                .isEqualTo(true);
    }

    @org.apache.flink.agents.api.annotation.Tool
    public static String label(
            @ToolParam(name = "count") int count,
            @ToolParam(name = "tenant", injected = true, key = "request.tenant") String tenant) {
        return tenant + "-" + count;
    }

    private static org.apache.flink.agents.api.tools.FunctionTool pythonLabelTool() {
        return new org.apache.flink.agents.api.tools.FunctionTool(
                org.apache.flink.agents.api.function.PythonFunction.of(
                        "flink_agents.runtime.tests.tool_response_bridge", "label"));
    }

    @Test
    void resolvesJavaToolsAndPromptsThroughPythonPlanAndContext() throws Exception {
        Agent agent =
                new Agent()
                        .addResource(
                                "label",
                                ResourceType.TOOL,
                                Tool.fromMethod(
                                        getClass().getMethod("label", int.class, String.class)))
                        .addResource("python_label", ResourceType.TOOL, pythonLabelTool())
                        .addResource("text", ResourceType.PROMPT, Prompt.fromText("Hello {name}"))
                        .addResource(
                                "messages",
                                ResourceType.PROMPT,
                                Prompt.fromMessages(
                                        List.of(new ChatMessage(MessageRole.USER, "Hi {name}"))));
        AgentPlan javaPlan = new AgentPlan(agent);
        try (ResourceCache cache = new ResourceCache(javaPlan.getResourceProviders())) {
            JavaResourceAdapter javaAdapter =
                    new JavaResourceAdapter(
                            cache.getResourceContext(), getClass().getClassLoader());
            try (PythonResourceAdapterImpl adapter =
                    new PythonResourceAdapterImpl(
                            cache.getResourceContext(), manager, javaAdapter)) {
                String roundTrip =
                        (String)
                                interpreter.invoke(
                                        "bridge.check_java_plan",
                                        mapper.writeValueAsString(javaPlan),
                                        javaAdapter,
                                        adapter);
                AgentPlan restored = mapper.readValue(roundTrip, AgentPlan.class);
                try (ResourceCache restoredCache =
                        new ResourceCache(restored.getResourceProviders())) {
                    Tool tool = (Tool) restoredCache.getResource("label", ResourceType.TOOL);
                    assertThat(
                                    tool.call(new ToolParameters(Map.of("count", 2, "tenant", "a")))
                                            .getText())
                            .isEqualTo("a-2");
                }
            }
        }
    }

    @Test
    void resolvesPythonPlanToolsAndPromptsWithTheUserClassLoader() throws Exception {
        AgentPlan pythonPlan =
                mapper.readValue(
                        (String)
                                interpreter.invoke(
                                        "bridge.python_plan",
                                        getClass().getName(),
                                        new JavaResourceAdapter(null, getClass().getClassLoader())),
                        AgentPlan.class);
        try (ResourceCache pythonCache =
                        new ResourceCache(
                                pythonPlan.getResourceProviders(), getClass().getClassLoader());
                PythonResourceAdapterImpl adapter = pythonAdapter(pythonCache)) {
            PythonMCPResourceDiscovery.discoverPythonMCPResources(
                    pythonPlan.getResourceProviders(), adapter, pythonCache);
            FunctionTool local = (FunctionTool) pythonCache.getResource("local", ResourceType.TOOL);
            assertThat(local.getName()).isEqualTo("local");
            assertThat(local.getDescription()).isEqualTo("Return a tenant-specific label.");

            // Only the user class loader can resolve the Java method referenced by Python.
            FunctionTool foreign;
            ClassLoader workerLoader = ClassLoader.getPlatformClassLoader();
            try (TemporaryClassLoaderContext ignored =
                    TemporaryClassLoaderContext.of(workerLoader)) {
                foreign = (FunctionTool) pythonCache.getResource("foreign", ResourceType.TOOL);
                assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(workerLoader);
            }
            assertThat(foreign.getName()).isEqualTo("foreign");
            for (FunctionTool tool : List.of(local, foreign)) {
                assertThat(tool.getResourceContext()).isSameAs(pythonCache.getResourceContext());
                assertThat(tool.getInjectedArgs().get("tenant").getKey())
                        .isEqualTo("request.tenant");
                assertThat(
                                mapper.readTree(tool.getMetadata().getInputSchema())
                                        .get("properties")
                                        .fieldNames())
                        .toIterable()
                        .containsExactly("count");
                ToolResponse response =
                        tool.call(new ToolParameters(Map.of("count", 3, "tenant", "b")));
                assertThat(response.getText()).as(response.getError()).isEqualTo("b-3");
            }

            Prompt prompt = (Prompt) pythonCache.getResource("messages", ResourceType.PROMPT);
            assertThat(prompt.getResourceContext()).isSameAs(pythonCache.getResourceContext());
            assertThat(prompt.formatMessages(Map.of("name", "Ada")))
                    .containsExactly(new ChatMessage(MessageRole.USER, "Hi Ada"));
            Prompt text = (Prompt) pythonCache.getResource("text", ResourceType.PROMPT);
            assertThat(text.formatString(Map.of("name", "Ada"))).isEqualTo("Hello Ada");
        }
    }

    @Test
    void pythonConnectionSharesJavaToolStateAndReentersPythonThroughProxies() throws Exception {
        AgentPlan plan =
                new AgentPlan(
                        new Agent()
                                .addResource("python_label", ResourceType.TOOL, pythonLabelTool())
                                .addResource(
                                        "connection",
                                        ResourceType.CHAT_MODEL_CONNECTION,
                                        new PythonResourceDescriptor(
                                                "flink_agents.runtime.tests.tool_response_bridge",
                                                "ToolConnection",
                                                Map.of())));
        Tool counter =
                new Tool(new ToolMetadata("counter", "Count calls", "{}")) {
                    private int calls;

                    @Override
                    public ToolType getToolType() {
                        return ToolType.FUNCTION;
                    }

                    @Override
                    public ToolResponse call(ToolParameters parameters) {
                        return ToolResponse.text(Integer.toString(++calls));
                    }
                };
        ResourceCache cache = new ResourceCache(plan.getResourceProviders());
        try (PythonResourceAdapterImpl adapter = pythonAdapter(cache);
                cache) {
            adapter.open();
            PythonMCPResourceDiscovery.discoverPythonMCPResources(
                    plan.getResourceProviders(), adapter, cache);
            cache.put("counter", ResourceType.TOOL, counter);
            Tool label = (Tool) cache.getResource("python_label", ResourceType.TOOL);
            BaseChatModelConnection model =
                    (BaseChatModelConnection)
                            cache.getResource("connection", ResourceType.CHAT_MODEL_CONNECTION);
            // Each chat invokes both the supplied proxies and the ones resolved by name.
            for (int i = 0; i < 25; i++) {
                String tenant = "tenant" + i;
                String result =
                        model.chat(
                                        List.of(ChatMessage.user(tenant)),
                                        List.of(counter, label),
                                        Map.of())
                                .getText();
                assertThat(result)
                        .isEqualTo(tenant + "-" + (2 * i + 1) + "," + tenant + "-" + (2 * i + 2));
            }
        }
    }

    @Test
    void javaChatModelResolvesHookedPythonFunctionAndCustomTool() throws Exception {
        AgentPlan plan =
                mapper.readValue(
                        (String)
                                interpreter.invoke(
                                        "bridge.custom_tool_plan",
                                        OpenAICompletionsSetup.class.getName()),
                        AgentPlan.class);
        try (ResourceCache cache =
                        new ResourceCache(
                                plan.getResourceProviders(),
                                plan.getHookBindings(),
                                getClass().getClassLoader(),
                                () -> null,
                                plan.getConfig());
                PythonResourceAdapterImpl adapter = pythonAdapter(cache)) {
            PythonMCPResourceDiscovery.discoverPythonMCPResources(
                    plan.getResourceProviders(), adapter, cache);
            cache.put(
                    "connection",
                    ResourceType.CHAT_MODEL_CONNECTION,
                    new ChatModelDefaultsBridgeTest.ModelNameConnection());
            BaseChatModelSetup model =
                    (BaseChatModelSetup) cache.getResource("model", ResourceType.CHAT_MODEL);
            assertThat(model.getTools())
                    .extracting(Tool::getName)
                    .containsExactly("lookup", "search");
            Tool tool = model.getTools().get(0);
            assertThat(tool).isInstanceOf(PythonTool.class);
            assertThat(tool.getDescription()).isEqualTo("Look up an item");
            assertThat(tool.getToolType()).isEqualTo(ToolType.REMOTE_FUNCTION);
            assertThat(
                            mapper.readTree(tool.getMetadata().getInputSchema())
                                    .at("/properties/query/type")
                                    .asText())
                    .isEqualTo("string");
            assertThatThrownBy(() -> tool.call(new ToolParameters(Map.of("query", "flink"))))
                    .isInstanceOf(UnsupportedOperationException.class);
            Tool search = model.getTools().get(1);
            assertThat(search.call(new ToolParameters(Map.of("query", "flink"))).getText())
                    .isEqualTo("Found flink-hooked");
        }
    }

    @Test
    void resolvesBuiltInsAcrossPlanAndContextBoundaries(@TempDir Path skills) throws Exception {
        Files.writeString(
                Files.createDirectory(skills.resolve("guide")).resolve("SKILL.md"),
                "---\nname: guide\ndescription: Test guide\n---\nguide contents\n");
        Agent agent =
                new Agent()
                        .addResource(
                                "model",
                                ResourceType.CHAT_MODEL,
                                new ResourceDescriptor(
                                        OpenAICompletionsSetup.class.getName(),
                                        Map.of(
                                                "connection",
                                                "connection",
                                                "tools",
                                                List.of("bash"))))
                        .addResource(
                                "guides",
                                ResourceType.SKILLS,
                                Skills.fromLocalDir(skills.toString()))
                        .addResource(
                                "search",
                                ResourceType.TOOL,
                                org.apache.flink.agents.api.tools.VectorStoreSearchTool.builder()
                                        .name("search")
                                        .description("Search docs")
                                        .vectorStore("docs")
                                        .maxResults(7)
                                        .build());
        AgentPlan javaPlan = new AgentPlan(agent);
        try (ResourceCache cache = new ResourceCache(javaPlan.getResourceProviders());
                PythonResourceAdapterImpl adapter = pythonAdapter(cache)) {
            assertThat(
                            interpreter.invoke(
                                    "bridge.check_java_builtins",
                                    mapper.writeValueAsString(javaPlan),
                                    adapter))
                    .isEqualTo(true);

            AgentPlan pythonPlan =
                    mapper.readValue(
                            (String)
                                    interpreter.invoke(
                                            "bridge.python_builtins",
                                            OpenAICompletionsSetup.class.getName(),
                                            skills.toString()),
                            AgentPlan.class);
            ResourceCache pythonCache = new ResourceCache(pythonPlan.getResourceProviders());
            try (PythonResourceAdapterImpl pythonAdapter = pythonAdapter(pythonCache);
                    pythonCache) {
                pythonAdapter.open();
                PythonMCPResourceDiscovery.discoverPythonMCPResources(
                        pythonPlan.getResourceProviders(), pythonAdapter, pythonCache);
                EmbeddingResultBridgeTest.FixtureSetup embedding =
                        new EmbeddingResultBridgeTest.FixtureSetup();
                embedding.open();
                pythonCache.put("embedding", ResourceType.EMBEDDING_MODEL, embedding);
                pythonCache.put(
                        "connection",
                        ResourceType.CHAT_MODEL_CONNECTION,
                        new ChatModelDefaultsBridgeTest.ModelNameConnection());
                BaseChatModelSetup model =
                        (BaseChatModelSetup)
                                pythonCache.getResource("model", ResourceType.CHAT_MODEL);
                assertThat(model.getTools())
                        .extracting(Tool::getName)
                        .containsExactly("bash", "load_skill");
                Tool bash = model.getTools().get(0);
                assertThat(bash.getMetadata().getInputSchema()).contains("command");
                assertThat(bash.call(new ToolParameters(Map.of("command", "echo hello"))).getText())
                        .contains("Command rejected");
                Tool search = (Tool) pythonCache.getResource("search", ResourceType.TOOL);
                assertThat(search.getDescription()).isEqualTo("Search docs");
                assertThat(search.getMetadata().getInputSchema()).contains("query");
                assertThat(search.call(new ToolParameters(Map.of("query", "flink"))).getText())
                        .isEqualTo("No relevant documents found.");
                assertThat(
                                model.getTools()
                                        .get(1)
                                        .call(new ToolParameters(Map.of("name", "guide")))
                                        .getText())
                        .contains("guide contents");
            }
        }
    }

    public static ToolResponse mediaResponse() {
        return ToolResponse.success(
                        List.of(
                                new TextBlock("before"),
                                ImageBlock.fromBytes("image/png", new byte[] {(byte) 0xff, 0}),
                                new TextBlock("after")))
                .withMetadata(Map.of("binary", new byte[] {(byte) 0xff, 0}));
    }

    public static ToolResponse failedResponse() {
        return ToolResponse.error("diagnostic only")
                .withBlocks(List.of(new TextBlock("model sees this")));
    }
}
