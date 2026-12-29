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
package org.apache.flink.agenticstreams.resource.test;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAICompletionsSetup;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.plan.resource.python.PythonTool;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;
import org.apache.flink.agenticstreams.runtime.JavaMCPResourceDiscovery;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonResourceAdapterImpl;
import org.apache.flink.util.TemporaryClassLoaderContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pemja.core.PythonException;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
        while (root != null && !Files.exists(root.resolve("python/flink_agentic_streams"))) {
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
        interpreter.exec("from flink_agentic_streams.runtime import python_java_utils");
        interpreter.exec(
                "from flink_agentic_streams.runtime.tests import tool_response_bridge as bridge");
    }

    @AfterEach
    void closeInterpreter() throws Exception {
        if (manager != null) {
            manager.close();
        }
    }

    @Test
    void preservesBlocksAndBinaryMetadataThroughBothBridgeDirections() throws Exception {
        FunctionTool tool =
                FunctionTool.forResource(
                        "media_response",
                        new PythonFunction(
                                "flink_agentic_streams.runtime.tests.tool_response_bridge",
                                "media_response"),
                        Map.of());
        tool.setPythonResourceAdapter(new PythonResourceAdapterImpl(null, manager));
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
    void pythonToolPropagatesFailuresToTheJavaCaller() throws Exception {
        Agent agent =
                new Agent()
                        .addResource(
                                "fail",
                                ResourceType.TOOL,
                                new PythonResourceDescriptor(
                                        "flink_agentic_streams.runtime.tests.tool_response_bridge",
                                        "FailingTool",
                                        Map.of()));
        AgentPlan plan = new AgentPlan(agent);
        ResourceCache cache = new ResourceCache(plan.getResourceProviders());
        try (PythonResourceScope scope = new PythonResourceScope(manager, plan, cache);
                cache) {
            Tool tool = (Tool) cache.getResource("fail", ResourceType.TOOL);
            assertThatThrownBy(() -> tool.call(new ToolParameters(Map.of("failure", "framework"))))
                    .isInstanceOf(UncapturableException.class);
            for (String kind : List.of("cancel", "async_cancel")) {
                assertThatThrownBy(() -> tool.call(new ToolParameters(Map.of("failure", kind))))
                        .isInstanceOf(CancellationException.class);
            }
            assertThatThrownBy(() -> tool.call(new ToolParameters(Map.of("failure", "interrupt"))))
                    .isInstanceOf(CancellationException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThatThrownBy(() -> tool.call(new ToolParameters(Map.of("failure", "ordinary"))))
                    .isInstanceOf(PythonException.class)
                    .hasMessageContaining("ordinary");
        }
    }

    @Test
    void preservesFailedResponseBlocksAndErrorFromPythonTool() {
        FunctionTool tool =
                FunctionTool.forResource(
                        "failed_response",
                        new PythonFunction(
                                "flink_agentic_streams.runtime.tests.tool_response_bridge",
                                "failed_response"),
                        Map.of());
        tool.setPythonResourceAdapter(new PythonResourceAdapterImpl(null, manager));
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

    @org.apache.flink.agenticstreams.api.annotation.Tool
    public static String label(
            @ToolParam(name = "count") int count,
            @ToolParam(name = "tenant", injected = true, key = "request.tenant") String tenant) {
        return tenant + "-" + count;
    }

    private static org.apache.flink.agenticstreams.api.tools.FunctionTool pythonLabelTool() {
        return new org.apache.flink.agenticstreams.api.tools.FunctionTool(
                org.apache.flink.agenticstreams.api.function.PythonFunction.of(
                        "flink_agentic_streams.runtime.tests.tool_response_bridge", "label"));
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
            String roundTrip =
                    (String)
                            interpreter.invoke(
                                    "bridge.check_java_plan",
                                    mapper.writeValueAsString(javaPlan),
                                    javaAdapter);
            AgentPlan restored = mapper.readValue(roundTrip, AgentPlan.class);
            try (ResourceCache restoredCache = new ResourceCache(restored.getResourceProviders())) {
                Tool tool = (Tool) restoredCache.getResource("label", ResourceType.TOOL);
                assertThat(
                                tool.call(new ToolParameters(Map.of("count", 2, "tenant", "a")))
                                        .getText())
                        .isEqualTo("a-2");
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
                PythonResourceScope scope =
                        new PythonResourceScope(manager, pythonPlan, pythonCache)) {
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

    /** A declared tool owns its counter. Discovered tools share the server's counter. */
    public static class CounterTool extends Tool {
        private final AtomicInteger calls;

        public CounterTool() {
            this(new AtomicInteger());
        }

        CounterTool(AtomicInteger calls) {
            super(new ToolMetadata("counter", "Count calls", "{}"));
            this.calls = calls;
        }

        @Override
        @JsonIgnore
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return ToolResponse.text(Integer.toString(calls.incrementAndGet()));
        }
    }

    /** Each discovery returns a fresh tool backed by the server's counter. */
    public static class CounterServer extends Resource {
        private final AtomicInteger calls = new AtomicInteger();

        public CounterServer(ResourceDescriptor descriptor, ResourceContext context) {
            super(descriptor, context);
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.MCP_SERVER;
        }

        public List<Tool> listTools() {
            return List.of(new CounterTool(calls));
        }

        public boolean supportsPrompts() {
            return false;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pythonConnectionSharesDeclaredToolOrMcpServerState(boolean declared) throws Exception {
        Agent agent =
                new Agent()
                        .addResource("python_label", ResourceType.TOOL, pythonLabelTool())
                        .addResource(
                                "connection",
                                ResourceType.CHAT_MODEL_CONNECTION,
                                new PythonResourceDescriptor(
                                        "flink_agentic_streams.runtime.tests.tool_response_bridge",
                                        "ToolConnection",
                                        Map.of()));
        if (declared) {
            agent.addResource("counter", ResourceType.TOOL, new CounterTool());
        } else {
            agent.addResource(
                    "counters",
                    ResourceType.MCP_SERVER,
                    new ResourceDescriptor(CounterServer.class.getName(), Map.of()));
        }
        AgentPlan plan = new AgentPlan(agent);
        ResourceCache cache = new ResourceCache(plan.getResourceProviders());
        JavaMCPResourceDiscovery.discoverJavaMCPResources(plan.getResourceProviders(), cache);
        try (PythonResourceScope scope = new PythonResourceScope(manager, plan, cache);
                cache) {
            Tool counter = (Tool) cache.getResource("counter", ResourceType.TOOL);
            Tool label = (Tool) cache.getResource("python_label", ResourceType.TOOL);
            BaseChatModelConnection model =
                    (BaseChatModelConnection)
                            cache.getResource("connection", ResourceType.CHAT_MODEL_CONNECTION);
            assertThat(
                            model.chat(
                                            List.of(ChatMessage.user("hello")),
                                            List.of(counter, label),
                                            Map.of())
                                    .getText())
                    .isEqualTo("counter, python_label");
            assertThat(counter.call(new ToolParameters()).getText()).isEqualTo("1");
            assertThat(
                            interpreter.invoke(
                                    "bridge.call_counter", scope.executor.getPythonRunnerContext()))
                    .isEqualTo("2");
        }
    }

    public static ToolHookContext tagCounter(ToolHookContext ctx) {
        return ctx.setResult(ToolResponse.text(ctx.getResult().getText() + "+hook"));
    }

    @Test
    void customJavaToolRunsItsHookOncePerCallFromEitherLanguage() throws Exception {
        Agent agent = new Agent().addResource("counter", ResourceType.TOOL, new CounterTool());
        agent.addResource(
                "tag",
                ResourceType.HOOK,
                Hook.fromMethod(getClass().getMethod("tagCounter", ToolHookContext.class)));
        agent.addHooks(
                HookTarget.tools(List.of("counter")), ToolHookPoint.POST_CALL, List.of("tag"));
        AgentPlan plan = new AgentPlan(agent);
        try (ResourceCache cache = cacheWithHooks(plan);
                PythonResourceScope scope = new PythonResourceScope(manager, plan, cache)) {
            Tool tool = (Tool) cache.getResource("counter", ResourceType.TOOL);
            assertThat(tool.call(new ToolParameters()).getText()).isEqualTo("1+hook");
            assertThat(
                            interpreter.invoke(
                                    "bridge.call_counter", scope.executor.getPythonRunnerContext()))
                    .isEqualTo("2+hook");
        }
    }

    private ResourceCache cacheWithHooks(AgentPlan plan) {
        return new ResourceCache(
                plan.getResourceProviders(),
                plan.getHookBindings(),
                getClass().getClassLoader(),
                () -> null,
                plan.getConfig());
    }

    public static class LookupConnection extends BaseChatModelConnection {
        public LookupConnection(ResourceDescriptor descriptor, ResourceContext context) {
            super(descriptor, context);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
            assertThat(tools).hasOnlyElementsOfType(PythonTool.class);
            assertThat(tools.get(1).getDescription()).isEqualTo("Look up an item");
            assertThat(tools.get(1).getMetadata().getInputSchema()).contains("query");
            return new ChatResult(
                    ChatMessage.assistant(tools.get(0).getName() + ", " + tools.get(1).getName()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void javaChatModelResolvesHookedPythonFunctionAndCustomTool(boolean descriptor)
            throws Exception {
        AgentPlan plan =
                mapper.readValue(
                        (String)
                                interpreter.invoke(
                                        "bridge.custom_tool_plan",
                                        OpenAICompletionsSetup.class.getName(),
                                        LookupConnection.class.getName(),
                                        descriptor),
                        AgentPlan.class);
        try (ResourceCache cache = cacheWithHooks(plan);
                PythonResourceScope scope = new PythonResourceScope(manager, plan, cache)) {
            assertThat(
                            interpreter.invoke(
                                    "bridge.chat_with_lookup",
                                    scope.executor.getPythonRunnerContext()))
                    .isEqualTo("lookup, inline");
            BaseChatModelSetup model =
                    (BaseChatModelSetup) cache.getResource("model", ResourceType.CHAT_MODEL);
            assertThat(model.getTools())
                    .extracting(Tool::getName)
                    .containsExactly("lookup", "search");
            Tool tool = model.getTools().get(0);
            assertThat(tool.getDescription()).isEqualTo("Look up an item");
            assertThat(tool.getToolType()).isEqualTo(ToolType.REMOTE_FUNCTION);
            assertThat(
                            mapper.readTree(tool.getMetadata().getInputSchema())
                                    .at("/properties/query/type")
                                    .asText())
                    .isEqualTo("string");
            assertThat(tool.call(new ToolParameters(Map.of("query", "flink"))).getText())
                    .isEqualTo("Found flink-hooked");
            Tool search = model.getTools().get(1);
            assertThat(search.call(new ToolParameters(Map.of("query", "flink"))).getText())
                    .isEqualTo("Found flink-hooked");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void skillDiscoveryAndLoadShareOneExtraction(boolean pythonFirst, @TempDir Path temp)
            throws Exception {
        Path archive = temp.resolve("skills.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("guide/SKILL.md"));
            zip.write(
                    "---\nname: guide\ndescription: First version\n---\noriginal body\n"
                            .getBytes(StandardCharsets.UTF_8));
        }
        var agent =
                new Agent()
                        .addResource(
                                "guides",
                                ResourceType.SKILLS,
                                Skills.fromLocalDir(archive.toString()));
        var plan = new AgentPlan(agent);
        Path directory;
        try (var cache = new ResourceCache(plan.getResourceProviders())) {
            var context = cache.getResourceContext();
            try (var scope = new PythonResourceScope(manager, plan, cache)) {
                var runner = scope.executor.getPythonRunnerContext();
                if (pythonFirst) {
                    assertThat(interpreter.invoke("bridge.skill_prompt", runner).toString())
                            .contains("First version");
                } else {
                    assertThat(context.generateAvailableSkillsPrompt(List.of("guide")))
                            .contains("First version");
                }
                // Loading from the other language must not reopen the source.
                Files.delete(archive);
                String result;
                if (pythonFirst) {
                    Tool load = (Tool) cache.getResource("load_skill", ResourceType.TOOL);
                    result = load.call(new ToolParameters(Map.of("name", "guide"))).getText();
                } else {
                    result = (String) interpreter.invoke("bridge.load_guide", runner);
                }
                directory = Path.of(context.getSkillDirs(List.of("guide")).get(0));
                assertThat(result).contains("original body", directory.toString());
                try (var child = new ResourceCache(Map.of(), getClass().getClassLoader(), cache)) {
                    assertThat(child.getResourceContext().getSkillDirs(List.of("guide")))
                            .containsExactly(directory.toString());
                }
            }
            assertThat(directory).exists();
        }
        assertThat(directory).doesNotExist();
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
                                org.apache.flink.agenticstreams.api.tools.VectorStoreSearchTool
                                        .builder()
                                        .name("search")
                                        .description("Search docs")
                                        .vectorStore("docs")
                                        .maxResults(7)
                                        .build());
        AgentPlan javaPlan = new AgentPlan(agent);
        assertThat(
                        interpreter.invoke(
                                "bridge.check_java_builtins", mapper.writeValueAsString(javaPlan)))
                .isEqualTo(true);

        AgentPlan pythonPlan =
                mapper.readValue(
                        (String)
                                interpreter.invoke(
                                        "bridge.python_builtins",
                                        OpenAICompletionsSetup.class.getName(),
                                        skills.toString(),
                                        EmbeddingResultBridgeTest.FixtureSetup.class.getName()),
                        AgentPlan.class);
        ResourceCache pythonCache = new ResourceCache(pythonPlan.getResourceProviders());
        try (PythonResourceScope scope = new PythonResourceScope(manager, pythonPlan, pythonCache);
                pythonCache) {
            EmbeddingResultBridgeTest.FixtureSetup embedding =
                    new EmbeddingResultBridgeTest.FixtureSetup();
            embedding.open();
            pythonCache.put("embedding", ResourceType.EMBEDDING_MODEL, embedding);
            pythonCache.put(
                    "connection",
                    ResourceType.CHAT_MODEL_CONNECTION,
                    new ChatModelDefaultsBridgeTest.ModelNameConnection());
            BaseChatModelSetup model =
                    (BaseChatModelSetup) pythonCache.getResource("model", ResourceType.CHAT_MODEL);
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
