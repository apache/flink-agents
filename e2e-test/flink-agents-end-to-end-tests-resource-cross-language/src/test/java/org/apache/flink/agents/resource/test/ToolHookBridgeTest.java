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
import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.ToolParam;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.function.PythonFunction;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.HookTarget;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.hooks.ToolHookPoint;
import org.apache.flink.agents.api.resource.PythonResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.FunctionTool;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.tools.HookedTool;
import org.apache.flink.agents.runtime.PythonMCPResourceDiscovery;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.python.utils.PythonResourceAdapterImpl;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercise cross-language hooks through both hosts' actual resource caches and Pemja. */
public class ToolHookBridgeTest {
    private static final String MODULE = "flink_agents.runtime.tests.tool_hook_bridge";

    @org.apache.flink.agents.api.annotation.Tool
    public static String echo(
            @ToolParam(name = "value") String value,
            @ToolParam(name = "options") Map<String, String> options) {
        return value + "-" + options.put("label", "tool");
    }

    public static ToolHookContext prepareJava(ToolHookContext ctx) {
        ToolParameters parameters = ctx.getRequest().getParameters();
        String value = parameters.getParameter("value", String.class);
        if ("deny".equals(value)) {
            ctx.rejectToolCall("blocked");
            return ctx;
        }
        if (!"skip".equals(value)) {
            parameters.addParameter("value", "updated");
            Map<String, String> options = (Map<String, String>) parameters.getParameter("options");
            options.put("label", "edited");
            if ("replace-context".equals(value)) {
                return new HookedTool.Context(ctx.getRequest(), ctx.getResult());
            }
            return "cached".equals(value) ? ctx.setResult(ToolResponse.text("cached")) : ctx;
        }
        return ctx.replaceArguments(new ToolParameters(Map.of("value", "updated")))
                .setResult(ToolResponse.text("cached"));
    }

    public static ToolHookContext recordJava(ToolHookContext ctx) {
        assertThat(ctx.getRequest().getParameters().getParameter("value")).isEqualTo("updated");
        assertThat(ctx.getRequest().getParameters().hasParameter("note")).isFalse();
        if (ctx.getRequest().getParameters().hasParameter("options")) {
            assertThat(ctx.getRequest().getParameters().getParameter("options"))
                    .isEqualTo(Map.of("label", "edited"));
        }
        ctx.getResult().getMetadata().put("java", ctx.getResult().getText());
        return ctx;
    }

    public static ToolHookContext appendJava(ToolHookContext ctx) {
        ToolParameters parameters = ctx.getRequest().getParameters();
        Object value = parameters.getParameter("value");
        parameters.addParameter("note", "java");
        parameters.addParameter("value", "changed");
        if (parameters.hasParameter("options")) {
            Map<String, String> options = parameters.getParameter("options", Map.class);
            assertThat(options.put("label", "first")).isEqualTo("edited");
        }
        return ctx.setResult(ToolResponse.text(ctx.getResult().getText() + "-" + value + "-java"));
    }

    public static void callEcho(Event event, RunnerContext ctx) throws Exception {
        Tool tool = (Tool) ctx.getResource("echo", ResourceType.TOOL);
        ToolResponse result =
                tool.call(parameters((String) InputEvent.fromEvent(event).getInput()));
        ctx.sendEvent(new OutputEvent(result.getText()));
    }

    public static ToolHookContext unnamedJava(ToolHookContext ctx) {
        assertThat(ctx.getRequest().getToolName()).isNull();
        if (ctx.getResult() == null) {
            return ctx.replaceArguments(new ToolParameters(Map.of("value", "updated")));
        }
        return ctx.setResult(ToolResponse.text(ctx.getResult().getText() + "-java"));
    }

    @Test
    @Timeout(60)
    void javaJobStartsPythonForItsOnlyToolHook() throws Exception {
        assertThat(runEchoJob(ToolHookPoint.PRE_CALL, "prepare_python"))
                .containsExactly("updated-edited");
    }

    @Test
    @Timeout(60)
    void invalidPythonPostHookFailsAtOperatorStartup() {
        assertThatThrownBy(() -> runEchoJob(ToolHookPoint.POST_CALL, "raw_echo"))
                .hasStackTraceContaining("Invalid tool hook 'audit'")
                .hasStackTraceContaining("Hook must accept one positional context parameter");
    }

    private List<Object> runEchoJob(String point, String function) throws Exception {
        Agent agent = new Agent();
        agent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                getClass().getMethod("callEcho", Event.class, RunnerContext.class));
        agent.addResource(
                "echo",
                ResourceType.TOOL,
                Tool.fromMethod(getClass().getMethod("echo", String.class, Map.class)));
        agent.addResource(
                "audit", ResourceType.HOOK, new Hook(PythonFunction.of(MODULE, function)));
        agent.addHooks(HookTarget.toolsMatching("ech.*"), point, List.of("audit"));

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        AgentsExecutionEnvironment agents = AgentsExecutionEnvironment.getExecutionEnvironment(env);
        try (CloseableIterator<Object> output =
                agents.fromDataStream(env.fromData("ok"), value -> value)
                        .apply(agent)
                        .toDataStream()
                        .collectAsync()) {
            agents.execute();
            List<Object> results = new ArrayList<>();
            output.forEachRemaining(results::add);
            return results;
        }
    }

    private static ResourceCache createCache(AgentPlan plan) {
        return new ResourceCache(
                plan.getResourceProviders(),
                plan.getHookBindings(),
                Thread.currentThread().getContextClassLoader(),
                () -> null,
                plan.getConfig());
    }

    private static PythonInterpreterConfig interpreterConfig() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agents"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        return PythonInterpreterConfig.newBuilder()
                .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                .addPythonPaths(root.resolve("python").toString())
                .build();
    }

    @Test
    void mcpToolsAcceptNamedAndDictionaryArgumentsAcrossBothHookDirections() throws Exception {
        PythonInterpreterConfig config = interpreterConfig();
        PythonInterpreter interpreter = new PythonInterpreter(config);
        Agent agent =
                new Agent()
                        .addResource(
                                "local",
                                ResourceType.MCP_SERVER,
                                new PythonResourceDescriptor(
                                        MODULE,
                                        "EchoMCPServer",
                                        Map.of("endpoint", "http://unused.invalid")));
        agent.addResource(
                "prepare", ResourceType.HOOK, new Hook(PythonFunction.of(MODULE, "prepare_mcp")));
        agent.addResource(
                "suffix", ResourceType.HOOK, new Hook(PythonFunction.of(MODULE, "append_python")));
        agent.addHooks(
                HookTarget.mcpTools("local", "ech.*"), ToolHookPoint.PRE_CALL, List.of("prepare"));
        agent.addHooks(HookTarget.mcpTools("local"), ToolHookPoint.POST_CALL, List.of("suffix"));
        AgentPlan plan = new AgentPlan(agent);
        JavaResourceAdapter javaAdapter =
                new JavaResourceAdapter(null, getClass().getClassLoader());
        try (PythonInterpreterManager manager =
                        new PythonInterpreterManager(
                                interpreter, () -> new PythonInterpreter(config));
                ResourceCache cache = createCache(plan);
                PythonResourceAdapterImpl adapter =
                        new PythonResourceAdapterImpl(
                                cache.getResourceContext(), manager, javaAdapter)) {
            interpreter.exec("from flink_agents.runtime import python_java_utils");
            interpreter.exec("from flink_agents.runtime.tests import tool_hook_bridge as bridge");
            PythonMCPResourceDiscovery.discoverPythonMCPResources(
                    plan.getResourceProviders(), adapter, cache);
            cache.validateToolHookBindings();
            for (boolean positional : List.of(false, true)) {
                assertThat(
                                interpreter.invoke(
                                        "bridge.call_mcp_with_java_hooks",
                                        javaAdapter,
                                        getClass().getName(),
                                        positional))
                        .isEqualTo("remote-updated-java");
                assertThat(interpreter.invoke("bridge.call_mcp_tool", adapter, positional))
                        .isEqualTo("remote-ok-pre-python");
            }
        }
    }

    @Test
    void javaHostNormalizesPythonResultsForMixedHooks() throws Exception {
        PythonInterpreterConfig config = interpreterConfig();
        PythonInterpreter interpreter = new PythonInterpreter(config);
        Agent agent = new Agent();
        agent.addResource(
                "check",
                ResourceType.HOOK,
                Hook.fromMethod(getClass().getMethod("prepareJava", ToolHookContext.class)));
        agent.addHooks(HookTarget.tools(List.of("echo")), ToolHookPoint.PRE_CALL, List.of("check"));
        FunctionTool resource = new FunctionTool(PythonFunction.of(MODULE, "raw_echo"));
        agent.addResource("echo", ResourceType.TOOL, resource);
        agent.addResource("plain", ResourceType.TOOL, resource);
        agent.addResource(
                "mixed", ResourceType.TOOL, new FunctionTool(PythonFunction.of(MODULE, "echo")));
        agent.addResource(
                "prepare",
                ResourceType.HOOK,
                new Hook(PythonFunction.of(MODULE, "prepare_python")));
        agent.addResource(
                "append", ResourceType.HOOK, new Hook(PythonFunction.of(MODULE, "append_python")));
        agent.addResource(
                "record",
                ResourceType.HOOK,
                Hook.fromMethod(getClass().getMethod("recordJava", ToolHookContext.class)));
        agent.addHooks(
                HookTarget.tools(List.of("mixed")), ToolHookPoint.PRE_CALL, List.of("prepare"));
        agent.addHooks(
                HookTarget.tools(List.of("mixed")),
                ToolHookPoint.POST_CALL,
                List.of("append", "record"));
        AgentPlan plan = new AgentPlan(agent);
        try (PythonInterpreterManager manager =
                        new PythonInterpreterManager(
                                interpreter, () -> new PythonInterpreter(config));
                ResourceCache cache = createCache(plan);
                PythonResourceAdapterImpl adapter =
                        new PythonResourceAdapterImpl(null, manager, null)) {
            interpreter.exec("from flink_agents.runtime import python_java_utils");
            PythonMCPResourceDiscovery.discoverPythonMCPResources(
                    plan.getResourceProviders(), adapter, cache);
            interpreter.exec("from flink_agents.runtime.tests import tool_hook_bridge as bridge");
            assertThat(
                            interpreter.invoke(
                                    "bridge.call_java_plan",
                                    new ObjectMapper().writeValueAsString(plan),
                                    new JavaResourceAdapter(null, getClass().getClassLoader())))
                    .isEqualTo("updated-edited-updated-python");
            Tool tool = (Tool) cache.getResource("echo", ResourceType.TOOL);
            assertThat(tool.call(parameters("ok")).getText()).isEqualTo("updated");
            assertThat(tool.call(parameters("cached")).getText()).isEqualTo("cached");
            Tool plain = (Tool) cache.getResource("plain", ResourceType.TOOL);
            assertThat(plain.call(parameters("ok")).getText()).isEqualTo("ok");
            Tool mixed = (Tool) cache.getResource("mixed", ResourceType.TOOL);
            assertThat(mixed.call(parameters("cached")).getText())
                    .isEqualTo("cached-updated-python");
            assertThat(mixed.call(parameters("ok")).getText())
                    .isEqualTo("updated-edited-updated-python");
        }
    }

    @Test
    void missingJavaPostHookFailsBeforeToolLookup() throws Exception {
        try (PythonInterpreter interpreter = new PythonInterpreter(interpreterConfig())) {
            interpreter.exec("from flink_agents.runtime.tests import tool_hook_bridge as bridge");
            String json =
                    (String)
                            interpreter.invoke(
                                    "bridge.invalid_java_hook_plan", getClass().getName());
            AgentPlan plan = new ObjectMapper().readValue(json, AgentPlan.class);
            try (ResourceCache cache = createCache(plan)) {
                assertThatThrownBy(cache::validateToolHookBindings)
                        .hasMessageContaining("bad")
                        .hasRootCauseInstanceOf(NoSuchMethodException.class);
                assertThat(cache.materializedResources(ResourceType.TOOL)).isEmpty();
            }
        }
    }

    @Test
    void foreignHooksTransformResultsInBothDirections() throws Exception {
        PythonInterpreterConfig config = interpreterConfig();
        PythonInterpreter interpreter = new PythonInterpreter(config);
        try (PythonInterpreterManager manager =
                new PythonInterpreterManager(interpreter, () -> new PythonInterpreter(config))) {
            interpreter.exec("from flink_agents.runtime import python_java_utils");
            interpreter.exec("from flink_agents.runtime.tests import tool_hook_bridge as bridge");
            Agent agent = new Agent();
            agent.addResource(
                    "echo",
                    ResourceType.TOOL,
                    Tool.fromMethod(getClass().getMethod("echo", String.class, Map.class)));
            agent.addResource(
                    "suffix",
                    ResourceType.HOOK,
                    new Hook(PythonFunction.of(MODULE, "append_python")));
            agent.addResource(
                    "prepare",
                    ResourceType.HOOK,
                    new Hook(PythonFunction.of(MODULE, "prepare_python")));
            agent.addHooks(
                    HookTarget.tools(List.of("echo")), ToolHookPoint.PRE_CALL, List.of("prepare"));
            agent.addResource(
                    "record",
                    ResourceType.HOOK,
                    new Hook(PythonFunction.of(MODULE, "record_python")));
            agent.addHooks(
                    HookTarget.tools(List.of("echo")),
                    ToolHookPoint.POST_CALL,
                    List.of("suffix", "record"));
            AgentPlan plan = new AgentPlan(agent);
            try (ResourceCache cache = createCache(plan);
                    PythonResourceAdapterImpl adapter =
                            new PythonResourceAdapterImpl(null, manager, null)) {
                PythonMCPResourceDiscovery.discoverPythonMCPResources(
                        plan.getResourceProviders(), adapter, cache);
                cache.validateToolHookBindings();
                assertThat(cache.materializedResources(ResourceType.TOOL)).isEmpty();
                Tool tool = (Tool) cache.getResource("echo", ResourceType.TOOL);
                assertThatThrownBy(() -> tool.call(parameters("deny"))).hasMessage("blocked");
                assertThat(tool.call(parameters("none")).getText()).isEqualTo("null-none-python");
                assertThat(tool.call(parameters("ok")).getMetadata().get("python"))
                        .isEqualTo("updated-edited-updated-python");
                assertThat(tool.call(parameters("cached")).getText())
                        .isEqualTo("cached-updated-python");
                assertThat(tool.call(parameters("skip")).getText())
                        .isEqualTo("cached-updated-python");
            }
            JavaResourceAdapter adapter =
                    new JavaResourceAdapter(null, getClass().getClassLoader());
            assertThatThrownBy(() -> runJavaToolHooks(interpreter, adapter, "deny"))
                    .hasMessageContaining("blocked");
            assertThatThrownBy(() -> runJavaToolHooks(interpreter, adapter, "replace-context"))
                    .hasMessageContaining("HookExecutionError")
                    .hasMessageContaining("Hook failed for tool echo");
            assertThat(runJavaToolHooks(interpreter, adapter, "ok"))
                    .isEqualTo("updated-edited-updated-java");
            assertThat(runJavaToolHooks(interpreter, adapter, "cached"))
                    .isEqualTo("cached-updated-java");
            assertThat(runJavaToolHooks(interpreter, adapter, "skip"))
                    .isEqualTo("cached-updated-java");
            assertThat(
                            interpreter.invoke(
                                    "bridge.run_unnamed_tool_hooks", adapter, getClass().getName()))
                    .isEqualTo("updated-java");
        }
    }

    private Object runJavaToolHooks(
            PythonInterpreter interpreter, JavaResourceAdapter adapter, String value)
            throws Exception {
        return interpreter.invoke(
                "bridge.run_java_tool_hooks", adapter, getClass().getName(), value);
    }

    private static ToolParameters parameters(String value) {
        return new ToolParameters(
                Map.of("value", value, "options", new HashMap<>(Map.of("label", "original"))));
    }
}
