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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.context.AsyncFuture;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.function.PythonFunction;
import org.apache.flink.agenticstreams.api.hooks.CallRejectedException;
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookExecutionException;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.resource.python.PythonMCPTool;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agenticstreams.plan.subagent.SubagentConstants;
import org.apache.flink.agenticstreams.plan.tools.AsyncTool;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;
import org.apache.flink.agenticstreams.plan.tools.ToolCallContext;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.util.TemporaryClassLoaderContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ToolHooksTest {
    public static class SearchAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Hook
        public static ToolHookContext prepare(ToolHookContext ctx) {
            String q = (String) ctx.getRequest().getParameters().getParameter("query");
            if ("skip".equals(q)) {
                return ctx.setResult(ToolResponse.text("cached"));
            }
            if ("deny".equals(q)) {
                return ctx.rejectToolCall("blocked");
            }
            return ctx.replaceArguments(new ToolParameters(Map.of("query", q + "!")));
        }

        @org.apache.flink.agenticstreams.api.annotation.Hook
        public static ToolHookContext tag(ToolHookContext ctx) {
            return ctx.setResult(ToolResponse.text(ctx.getResult().getText() + ":tag"));
        }

        @org.apache.flink.agenticstreams.api.annotation.Tool(
                preHooks = "prepare",
                postHooks = "tag")
        public static String search(@ToolParam(name = "query") String query) {
            return query;
        }
    }

    private static class InaccessibleHooks {
        public static ToolHookContext check(ToolHookContext ctx) {
            return ctx;
        }
    }

    public static ToolHookContext childTag(ToolHookContext ctx) {
        return ctx.setResult(ToolResponse.text(ctx.getResult().getText() + ":child"));
    }

    public static ToolHookContext invalid(ToolHookContext ctx) {
        assertThat(ctx.getRequest().getToolName()).isEqualTo("search");
        return ctx.rejectToolCall("late");
    }

    private static ResourceCache open(Agent agent, ResourceCache parent) throws Exception {
        AgentPlan plan = new AgentPlan(agent);
        return new ResourceCache(
                plan.getResourceProviders(),
                plan.getHookBindings(),
                ToolHooksTest.class.getClassLoader(),
                parent,
                null);
    }

    private static FunctionTool searchTool() throws Exception {
        return FunctionTool.forResource(
                "search",
                new JavaFunction(SearchAgent.class, "search", new Class<?>[] {String.class}),
                Map.of());
    }

    private static Tool mcpTool(String serverName) {
        PythonMCPTool tool = mock(PythonMCPTool.class);
        when(tool.getMcpServerName()).thenReturn(serverName);
        when(tool.getMetadata()).thenReturn(new ToolMetadata("search", "Search", "{}"));
        when(tool.call(any())).thenReturn(ToolResponse.text("q"));
        return tool;
    }

    private static ToolParameters args(String query) {
        return new ToolParameters(Map.of("query", query));
    }

    @Test
    void rejectsInaccessibleHookWhenBuildingPlan() throws Exception {
        Hook hook =
                Hook.fromMethod(InaccessibleHooks.class.getMethod("check", ToolHookContext.class));
        Agent agent = new Agent().addResource("check", ResourceType.HOOK, hook);
        assertThatThrownBy(() -> new AgentPlan(agent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not accessible")
                .hasMessageContaining("InaccessibleHooks.check");
    }

    public static ToolHookContext tagAll(ToolHookContext ctx) {
        return ctx.setResult(ToolResponse.text(ctx.getResult().getText() + ":all"));
    }

    public static ToolHookContext tagNamed(ToolHookContext ctx) {
        return ctx.setResult(ToolResponse.text(ctx.getResult().getText() + ":named"));
    }

    private static Hook testHook(String method) throws NoSuchMethodException {
        return Hook.fromMethod(ToolHooksTest.class.getMethod(method, ToolHookContext.class));
    }

    @Test
    void overlappingTargetsRunInBindingOrderOncePerMatch() throws Exception {
        Agent agent =
                new SearchAgent()
                        .addResource("all", ResourceType.HOOK, testHook("tagAll"))
                        .addResource("named", ResourceType.HOOK, testHook("tagNamed"))
                        .addHooks(HookTarget.allTools(), ToolHookPoint.POST_CALL, List.of("all"))
                        .addHooks(
                                HookTarget.toolsMatching("sea"),
                                ToolHookPoint.POST_CALL,
                                List.of("all"))
                        .addHooks(
                                HookTarget.toolsMatching("sea.*"),
                                ToolHookPoint.POST_CALL,
                                List.of("tag"))
                        .addHooks(
                                HookTarget.tools(List.of("search", "other", "search")),
                                ToolHookPoint.POST_CALL,
                                List.of("named"));
        try (ResourceCache cache = open(agent, null)) {
            assertThatThrownBy(cache::validateToolHookBindings).hasMessageContaining("other");
            cache.put("other", ResourceType.TOOL, searchTool());
            cache.validateToolHookBindings();
            Tool search = (Tool) cache.getResource("search", ResourceType.TOOL);
            assertThat(search.call(args("q")).getText()).isEqualTo("q!:tag:all:tag:named");
            Tool other = (Tool) cache.getResource("other", ResourceType.TOOL);
            assertThat(other.call(args("q")).getText()).isEqualTo("q:all:named");
        }
    }

    @Test
    void replacingMcpToolRetainsOnlyNameBinding() throws Exception {
        Agent agent =
                new SearchAgent()
                        .addResource("named", ResourceType.HOOK, testHook("tagNamed"))
                        .addHooks(
                                HookTarget.mcpTools("remote"),
                                ToolHookPoint.POST_CALL,
                                List.of("tag"))
                        .addHooks(
                                HookTarget.tools(List.of("lookup")),
                                ToolHookPoint.POST_CALL,
                                List.of("named"));
        try (ResourceCache cache = open(agent, null)) {
            cache.put("remote", ResourceType.MCP_SERVER, mock(Resource.class));
            cache.put("lookup", ResourceType.TOOL, mcpTool("remote"));
            cache.validateToolHookBindings();
            Tool original = (Tool) cache.getResource("lookup", ResourceType.TOOL);
            assertThat(original.call(args("q")).getText()).isEqualTo("q:tag:named");
            cache.put("lookup", ResourceType.TOOL, searchTool());
            Tool replacement = (Tool) cache.getResource("lookup", ResourceType.TOOL);
            assertThat(replacement.call(args("q")).getText()).isEqualTo("q:named");
        }
    }

    @Test
    void mcpTargetsUseDiscoveryScopeAndRespectToolShadowing() throws Exception {
        Agent child =
                new Agent()
                        .addResource("local", ResourceType.HOOK, testHook("childTag"))
                        .addHooks(
                                HookTarget.mcpTools("remote", "look.*"),
                                ToolHookPoint.POST_CALL,
                                List.of("local"));
        try (ResourceCache parent = open(new Agent(), null);
                ResourceCache cache = open(child, parent)) {
            assertThatThrownBy(cache::validateToolHookBindings).hasMessageContaining("remote");
            parent.put("remote", ResourceType.MCP_SERVER, mock(Resource.class));
            parent.put("lookup", ResourceType.TOOL, mcpTool("remote"));
            parent.put("look_up", ResourceType.TOOL, mcpTool("another"));
            parent.put("search", ResourceType.TOOL, mcpTool("remote"));
            cache.validateToolHookBindings();
            try (ResourceCache sibling = open(child, parent)) {
                sibling.put("remote", ResourceType.MCP_SERVER, mock(Resource.class));
                sibling.validateToolHookBindings();
                assertThat(sibling.getResource("lookup", ResourceType.TOOL))
                        .isNotInstanceOf(HookedTool.class);
            }
            Tool inherited = (Tool) cache.getResource("lookup", ResourceType.TOOL);
            assertThat(inherited.call(args("q")).getText()).isEqualTo("q:child");
            assertThat(cache.getResource("look_up", ResourceType.TOOL))
                    .isNotInstanceOf(HookedTool.class);
            assertThat(cache.getResource("search", ResourceType.TOOL))
                    .isNotInstanceOf(HookedTool.class);
            Tool local = searchTool();
            cache.put("lookup", ResourceType.TOOL, local);
            assertThat(cache.getResource("lookup", ResourceType.TOOL)).isSameAs(local);
        }
    }

    @Test
    void rejectsUnsupportedToolHookPointAtInitialization() {
        Agent agent =
                new SearchAgent()
                        .addHooks(
                                HookTarget.tools(List.of("search")),
                                "pre-call",
                                List.of("prepare"));
        assertThatThrownBy(() -> open(agent, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pre-call")
                .hasMessageContaining("search");
    }

    @Test
    void pythonHookRequiresAdapterWhenResolvingTool() throws Exception {
        Agent agent = new SearchAgent();
        agent.addResource(
                "foreign", ResourceType.HOOK, new Hook(PythonFunction.of("example", "audit")));
        agent.addHooks(
                HookTarget.tools(List.of("search")), ToolHookPoint.POST_CALL, List.of("foreign"));
        try (ResourceCache cache = open(agent, null)) {
            assertThatThrownBy(() -> cache.getResource("search", ResourceType.TOOL))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Python tool hook needs a Python runtime");
        }
    }

    @Test
    void validatesOnlyBoundHooksOncePerScope() throws Exception {
        Agent agent = new SearchAgent();
        agent.addResource(
                "audit", ResourceType.HOOK, new Hook(PythonFunction.of("example", "audit")));
        agent.addResource(
                "unused", ResourceType.HOOK, new Hook(PythonFunction.of("example", "unused")));
        agent.addHooks(
                HookTarget.tools(List.of("search")), ToolHookPoint.PRE_CALL, List.of("audit"));
        agent.addHooks(
                HookTarget.tools(List.of("search")), ToolHookPoint.POST_CALL, List.of("audit"));
        try (ResourceCache cache = open(agent, null)) {
            PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
            cache.bindPythonResourceAdapter(adapter);
            cache.validateToolHookBindings();
            assertThat(cache.materializedResources(ResourceType.TOOL)).isEmpty();
            cache.getResource("search", ResourceType.TOOL);
            verify(adapter).validatePythonToolHook("example", "audit");
            verify(adapter, never()).validatePythonToolHook("example", "unused");
        }
    }

    @Test
    void transportedToolAndHooksUseTheJobClassLoader() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AgentPlan restored =
                mapper.readValue(
                        mapper.writeValueAsBytes(new AgentPlan(new SearchAgent())),
                        AgentPlan.class);
        try (ResourceCache cache =
                        new ResourceCache(
                                restored.getResourceProviders(),
                                restored.getHookBindings(),
                                getClass().getClassLoader(),
                                () -> null,
                                restored.getConfig());
                TemporaryClassLoaderContext ignored =
                        TemporaryClassLoaderContext.of(ClassLoader.getPlatformClassLoader())) {
            cache.validateToolHookBindings();
            Tool tool = (Tool) cache.getResource("search", ResourceType.TOOL);
            assertThat(Thread.currentThread().getContextClassLoader())
                    .isSameAs(ClassLoader.getPlatformClassLoader());
            assertThat(tool.call(args("q")).getText()).isEqualTo("q!:tag");
        }
    }

    @Test
    void rejectionIsFinal() {
        HookedTool.Context ctx =
                new HookedTool.Context(ToolCallRequest.of("search", args("q")), null);
        assertThat(ctx.rejectToolCall("denied")).isSameAs(ctx);
        assertThatThrownBy(() -> ctx.replaceArguments(args("other")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ctx.setResult(ToolResponse.text("cached")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ctx.rejectToolCall("other"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ctx.getRejection()).isEqualTo("denied");
        assertThat(ctx.getResult()).isNull();
    }

    @Test
    void rejectsReplacementContextBeforeToolExecution() {
        Tool raw = mock(Tool.class);
        when(raw.getMetadata()).thenReturn(new ToolMetadata("search", "Search", "{}"));
        Tool wrapped =
                new HookedTool(
                        raw,
                        List.of(ctx -> new HookedTool.Context(ctx.getRequest(), null)),
                        List.of());
        assertThatThrownBy(() -> wrapped.call(args("q")))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("A tool hook must return the supplied context");
        verify(raw, never()).call(any());
    }

    @Test
    void argumentReplacementPreservesTargetAndIsRejectedAfterResult() {
        Tool raw = mock(Tool.class);
        when(raw.getMetadata()).thenReturn(new ToolMetadata("search", "Search", "{}"));
        ToolParameters original = args("original");
        ToolParameters updated = args("updated");
        when(raw.call(updated)).thenReturn(ToolResponse.text("executed"));
        Tool wrapped =
                new HookedTool(
                        raw,
                        List.of(
                                ctx -> {
                                    assertThat(ctx.replaceArguments(updated)).isSameAs(ctx);
                                    assertThat(ctx.getRequest().getToolName()).isEqualTo("search");
                                    assertThat(ctx.getRequest().getParameters()).isSameAs(updated);
                                    return ctx;
                                }),
                        List.of(
                                ctx -> {
                                    assertThat(ctx.getRequest().getToolName()).isEqualTo("search");
                                    assertThatThrownBy(() -> ctx.replaceArguments(original))
                                            .isInstanceOf(IllegalArgumentException.class)
                                            .hasMessage(
                                                    "Can only replace arguments before calling the tool");
                                    return ctx;
                                }));
        assertThat(wrapped.call(original).getText()).isEqualTo("executed");
        verify(raw).call(updated);
        verify(raw, never()).call(original);
    }

    private static List<String> regions(ToolParameters params) {
        Map<String, List<String>> filters = params.getParameter("filters", Map.class);
        return filters.get("regions");
    }

    @Test
    void hooksIsolateCallerArgumentsAndPostHookSnapshots() {
        Tool raw = mock(Tool.class);
        when(raw.getMetadata()).thenReturn(new ToolMetadata("search", "Search", "{}"));
        List<String> original = new ArrayList<>();
        ToolParameters params = new ToolParameters(Map.of("filters", Map.of("regions", original)));
        when(raw.call(any()))
                .thenAnswer(
                        invocation -> {
                            List<String> effective = regions(invocation.getArgument(0));
                            assertThat(effective).containsExactly("effective");
                            effective.add("tool");
                            return ToolResponse.text("executed");
                        });
        UnaryOperator<ToolHookContext> prepare =
                ctx -> {
                    regions(ctx.getRequest().getParameters()).add("effective");
                    return ctx;
                };
        Tool wrapped =
                new HookedTool(
                        raw,
                        List.of(prepare),
                        List.of(
                                ctx -> {
                                    ToolParameters snapshot = ctx.getRequest().getParameters();
                                    assertThat(regions(snapshot)).containsExactly("effective");
                                    regions(snapshot).add("first");
                                    snapshot.addParameter("filters", "replacement");
                                    assertThat(ctx.getResult().getText()).isEqualTo("executed");
                                    assertThat(ctx.setResult(ToolResponse.text("updated")))
                                            .isSameAs(ctx);
                                    return ctx;
                                },
                                ctx -> {
                                    assertThat(regions(ctx.getRequest().getParameters()))
                                            .containsExactly("effective");
                                    return ctx;
                                }));
        assertThat(wrapped.call(params).getText()).isEqualTo("updated");
        assertThat(original).isEmpty();

        UnaryOperator<ToolHookContext> reject =
                ctx -> {
                    assertThat(regions(ctx.getRequest().getParameters()))
                            .containsExactly("effective");
                    return ctx.rejectToolCall("denied");
                };
        Tool rejected = new HookedTool(raw, List.of(prepare, reject), List.of());
        assertThatThrownBy(() -> rejected.call(params))
                .isInstanceOf(CallRejectedException.class)
                .hasMessageContaining("denied");
        assertThat(original).isEmpty();
        verify(raw).call(any());
    }

    @Test
    void hooksRequireJsonBeforeExecution() {
        ToolResponse result = ToolResponse.text("ok");
        UnaryOperator<ToolHookContext> unexpected =
                ctx -> {
                    throw new AssertionError("unexpected hook");
                };
        for (Object invalid : List.of(new Object(), Map.of(1, "key"), Double.NaN)) {
            Tool raw = mock(Tool.class);
            when(raw.getMetadata()).thenReturn(new ToolMetadata("search", "Search", "{}"));
            ToolParameters params =
                    new ToolParameters(Map.of("filters", Map.of("nested", invalid)));
            when(raw.call(params)).thenReturn(result);
            assertInvalidJson(new HookedTool(raw, List.of(unexpected), List.of()), params);
            assertInvalidJson(new HookedTool(raw, List.of(), List.of(unexpected)), params);

            UnaryOperator<ToolHookContext> replace = ctx -> ctx.replaceArguments(params);
            ToolParameters valid = new ToolParameters(Map.of("filters", "valid"));
            assertInvalidJson(new HookedTool(raw, List.of(replace), List.of()), valid);
            assertInvalidJson(new HookedTool(raw, List.of(replace), List.of(unexpected)), valid);
            verify(raw, never()).call(any());
            assertThat(new HookedTool(raw, List.of(), List.of()).call(params)).isSameAs(result);
        }
    }

    private static void assertInvalidJson(Tool tool, ToolParameters params) {
        assertThatThrownBy(() -> tool.call(params))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("search.filters.nested");
    }

    @Test
    void scopedViewsDoNotOwnTheSharedTool() throws Exception {
        Agent root = new SearchAgent();
        // The child inherits the tool and appends a local post hook.
        Agent child = new Agent().addResource("local", ResourceType.HOOK, testHook("childTag"));
        child.addHooks(
                HookTarget.tools(List.of("search")), ToolHookPoint.POST_CALL, List.of("local"));
        try (ResourceCache parent = open(root, null);
                ResourceCache nested = open(child, parent);
                ResourceCache sibling = open(new Agent(), parent)) {
            Tool inherited = (Tool) nested.getResource("search", ResourceType.TOOL);
            assertThat(nested.getResource("search", ResourceType.TOOL)).isSameAs(inherited);
            assertThat(inherited.call(args("query")).getText()).isEqualTo("query!:tag:child");
            assertThat(inherited.call(args("skip")).getText()).isEqualTo("cached:tag:child");
            assertThatThrownBy(() -> inherited.call(args("deny")))
                    .isInstanceOf(CallRejectedException.class)
                    .hasMessage("blocked");

            Tool local = searchTool();
            nested.put("search", ResourceType.TOOL, local);
            HookedTool replacement = (HookedTool) nested.getResource("search", ResourceType.TOOL);
            assertThat(replacement.getDelegate()).isSameAs(local);
            assertThat(replacement.call(args("deny")).getText()).isEqualTo("deny:child");

            assertThat(
                            ((Tool) sibling.getResource("search", ResourceType.TOOL))
                                    .call(args("q"))
                                    .getText())
                    .isEqualTo("q!:tag");
        }
    }

    @Test
    void dynamicTargetValidationAndFailureCause() throws Exception {
        Agent agent =
                new SearchAgent().addResource("invalid", ResourceType.HOOK, testHook("invalid"));
        agent.addHooks(
                HookTarget.tools(List.of("remote")), ToolHookPoint.POST_CALL, List.of("invalid"));
        try (ResourceCache cache = open(agent, null)) {
            assertThatThrownBy(cache::validateToolHookBindings).hasMessageContaining("remote");
            Tool raw = searchTool();
            cache.put("remote", ResourceType.TOOL, raw);
            cache.validateToolHookBindings();
            Tool view = (Tool) cache.getResource("remote", ResourceType.TOOL);
            assertThatThrownBy(() -> view.call(args("q")))
                    .isInstanceOf(HookExecutionException.class)
                    .hasMessage("Hook failed for tool search")
                    .hasCauseInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void childInheritsHooksOnSubagentTool() throws Exception {
        String target = SubagentConstants.TOOL_NAME_PREFIX + "reviewer";
        Agent root =
                new SearchAgent()
                        .addHooks(
                                HookTarget.tools(List.of(target)),
                                ToolHookPoint.PRE_CALL,
                                List.of("prepare"));
        Agent child =
                new Agent()
                        .addResource(
                                "suffix",
                                ResourceType.HOOK,
                                Hook.fromMethod(
                                        SearchAgent.class.getMethod("tag", ToolHookContext.class)))
                        .addHooks(
                                HookTarget.allTools(), ToolHookPoint.POST_CALL, List.of("suffix"));
        try (ResourceCache parent = open(root, null);
                ResourceCache nested = open(child, parent)) {
            SubagentSetup setup = mock(SubagentSetup.class);
            when(setup.getInputSchema()).thenReturn("{}");
            parent.put("reviewer", ResourceType.AGENT, setup);
            nested.validateToolHookBindings();
            AsyncTool tool = (AsyncTool) nested.getResource(target, ResourceType.TOOL);
            assertThat(nested.getResourceContext().getSubagentTool("reviewer")).isSameAs(tool);
            assertThat(((Tool) tool).getResourceContext()).isSameAs(nested.getResourceContext());
            assertThat(
                            tool.callAsync(
                                            mock(RunnerContext.class),
                                            args("skip"),
                                            new ToolCallContext("id", true))
                                    .await()
                                    .getText())
                    .isEqualTo("cached:tag");
        }
    }

    private static <T> T onWorker(Callable<T> action) throws Exception {
        ExecutorService worker =
                Executors.newSingleThreadExecutor(
                        runnable -> {
                            Thread thread = new Thread(runnable, "worker");
                            thread.setDaemon(true);
                            return thread;
                        });
        try {
            return worker.submit(action).get(10, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }

    /** Regression: a worker's view is not cached, so it never shadows the init thread's. */
    @Test
    @Timeout(60)
    void workerBuildsUncachedViewFromInitializedResources() throws Exception {
        try (ResourceCache cache = open(new SearchAgent(), null)) {
            cache.eagerMaterialize(ResourceType.HOOK);
            cache.resolveResource("search", ResourceType.TOOL);

            Resource fromWorker = onWorker(() -> cache.getResource("search", ResourceType.TOOL));
            assertThat(fromWorker).isInstanceOf(HookedTool.class);
            assertThat(((Tool) fromWorker).call(args("q")).getText()).isEqualTo("q!:tag");

            Resource cached = cache.getResource("search", ResourceType.TOOL);
            assertThat(cached).isInstanceOf(HookedTool.class).isNotSameAs(fromWorker);
            assertThat(onWorker(() -> cache.getResource("search", ResourceType.TOOL)))
                    .isSameAs(cached);
        }
    }

    @Test
    @Timeout(60)
    void workerViewFailsFastOnUninitializedHook() throws Exception {
        try (ResourceCache cache = open(new SearchAgent(), null)) {
            cache.resolveResource("search", ResourceType.TOOL);

            assertThatThrownBy(() -> onWorker(() -> cache.getResource("search", ResourceType.TOOL)))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("resource 'prepare' of type HOOK")
                    .hasMessageContaining("asynchronous thread");
            assertThat(cache.getResource("search", ResourceType.TOOL))
                    .isInstanceOf(HookedTool.class);
        }
    }

    /**
     * Regression: a worker may build a cold inherited subagent view, which keeps the child's
     * context and hooks but is not cached.
     */
    @Test
    @Timeout(60)
    void workerBuildsColdInheritedSubagentView() throws Exception {
        String target = SubagentConstants.TOOL_NAME_PREFIX + "reviewer";
        Agent child =
                new Agent()
                        .addResource("all", ResourceType.HOOK, testHook("tagAll"))
                        .addHooks(HookTarget.allTools(), ToolHookPoint.POST_CALL, List.of("all"));
        try (ResourceCache parent = open(new Agent(), null);
                ResourceCache nested = open(child, parent)) {
            SubagentSetup setup = mock(SubagentSetup.class);
            when(setup.getInputSchema()).thenReturn("{\"type\":\"object\"}");
            when(setup.getDescription()).thenReturn("Reviews.");
            parent.put("reviewer", ResourceType.AGENT, setup);
            nested.eagerMaterialize(ResourceType.HOOK);

            Resource fromWorker = onWorker(() -> nested.getResource(target, ResourceType.TOOL));
            assertThat(fromWorker).isInstanceOf(AsyncHookedTool.class);
            ToolMetadata metadata = ((Tool) fromWorker).getMetadata();
            assertThat(metadata.getInputSchema()).isEqualTo("{\"type\":\"object\"}");
            assertThat(metadata.getDescription()).startsWith("Reviews.");
            assertThat(((Tool) fromWorker).getResourceContext())
                    .isSameAs(nested.getResourceContext());

            Resource cached = nested.getResource(target, ResourceType.TOOL);
            assertThat(cached).isInstanceOf(AsyncHookedTool.class).isNotSameAs(fromWorker);
            assertThat(onWorker(() -> nested.getResource(target, ResourceType.TOOL)))
                    .isSameAs(cached);
        }
    }

    @Test
    void asyncToolKeepsItsOwnExecutionBoundary() throws Exception {
        class AsyncSearch extends Tool implements AsyncTool {
            int calls;
            AsyncFuture<ToolResponse> lastFuture;

            AsyncSearch() {
                super(new ToolMetadata("async", "Async search", "{}"));
            }

            @Override
            public ToolType getToolType() {
                return ToolType.FUNCTION;
            }

            @Override
            public ToolResponse call(ToolParameters params) {
                throw new AssertionError("Unexpected sync call");
            }

            @Override
            public AsyncFuture<ToolResponse> callAsync(
                    RunnerContext ctx, ToolParameters params, ToolCallContext callContext) {
                calls++;
                lastFuture =
                        () -> {
                            if (params.hasParameter("steps")) {
                                List<String> steps = params.getParameter("steps", List.class);
                                steps.add("tool");
                            }
                            return ToolResponse.text((String) params.getParameter("query"));
                        };
                return lastFuture;
            }
        }
        AsyncSearch raw = new AsyncSearch();
        Agent agent =
                new SearchAgent()
                        .addHooks(
                                HookTarget.tools(List.of("async")),
                                ToolHookPoint.PRE_CALL,
                                List.of("prepare"))
                        .addHooks(
                                HookTarget.tools(List.of("async")),
                                ToolHookPoint.POST_CALL,
                                List.of("tag"));
        try (ResourceCache cache = open(agent, null)) {
            cache.put("async", ResourceType.TOOL, raw);
            AsyncTool wrapped = (AsyncTool) cache.getResource("async", ResourceType.TOOL);
            RunnerContext ctx = mock(RunnerContext.class);
            ToolCallContext call = new ToolCallContext("id", true);
            AsyncFuture<ToolResponse> future = wrapped.callAsync(ctx, args("q"), call);
            ToolResponse result = future.await();
            assertThat(result.getText()).isEqualTo("q!:tag");
            assertThat(future.await()).isSameAs(result);
            assertThat(wrapped.callAsync(ctx, args("skip"), call).await().getText())
                    .isEqualTo("cached:tag");
            AsyncHookedTool postOnly =
                    new AsyncHookedTool(raw, List.of(), List.of(SearchAgent::tag));
            assertThatThrownBy(
                            () ->
                                    postOnly.callAsync(
                                            ctx,
                                            new ToolParameters(Map.of("query", new Object())),
                                            call))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("async.query");
            UnaryOperator<ToolHookContext> invalidate =
                    hook -> {
                        hook.getRequest().getParameters().addParameter("query", Double.NaN);
                        return hook;
                    };
            AsyncTool invalid = new AsyncHookedTool(raw, List.of(invalidate), List.of());
            assertThatThrownBy(() -> invalid.callAsync(ctx, args("q"), call))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("async.query");
            assertThat(raw.calls).isOne();

            AsyncTool preOnly = new AsyncHookedTool(raw, List.of(SearchAgent::prepare), List.of());
            AsyncFuture<ToolResponse> original = preOnly.callAsync(ctx, args("q"), call);
            assertThat(original).isSameAs(raw.lastFuture);
            assertThat(original.await().getText()).isEqualTo("q!");

            List<String> steps = new ArrayList<>();
            AsyncTool snapshotTool =
                    new AsyncHookedTool(
                            raw,
                            List.of(
                                    hook -> {
                                        List<String> effective =
                                                hook.getRequest()
                                                        .getParameters()
                                                        .getParameter("steps", List.class);
                                        effective.add("pre");
                                        return hook;
                                    }),
                            List.of(
                                    hook -> {
                                        assertThat(
                                                        hook.getRequest()
                                                                .getParameters()
                                                                .getParameter("steps"))
                                                .isEqualTo(List.of("pre"));
                                        return hook.setResult(ToolResponse.text("checked"));
                                    }));
            AsyncFuture<ToolResponse> pending =
                    snapshotTool.callAsync(
                            ctx, new ToolParameters(Map.of("query", "q", "steps", steps)), call);
            assertThat(steps).isEmpty();
            assertThat(pending.await().getText()).isEqualTo("checked");
            assertThat(steps).isEmpty();
        }
    }

    @Test
    void yamlDeclarationRunsNamedPostHook(@TempDir Path dir) throws Exception {
        String cls = SearchAgent.class.getName();
        Path file = dir.resolve("agent.yaml");
        Files.writeString(
                file,
                "agents:\n  - name: test\n    hooks:\n      - {name: tag, type: java, function: '"
                        + cls
                        + ":tag', parameter_types: ["
                        + ToolHookContext.class.getName()
                        + "]}\n    tools:\n      - {name: search, type: java, function: '"
                        + cls
                        + ":search', parameter_types: [java.lang.String], post_hooks: [tag]}\n"
                        + "    hook_bindings:\n"
                        + "      - target: {tools_matching: 'sea.*'}\n"
                        + "        hook_point: post_call\n"
                        + "        hooks: [tag]\n");
        try (ResourceCache cache =
                open(YamlLoader.buildAgents(file).getAgents().get("test"), null)) {
            assertThat(
                            ((Tool) cache.getResource("search", ResourceType.TOOL))
                                    .call(args("q"))
                                    .getText())
                    .isEqualTo("q:tag:tag");
        }
    }

    @Test
    void pythonFacingAdapterInvokesJavaHook() throws Exception {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(null, ToolHooksTest.class.getClassLoader());
        Map<String, Object> change =
                adapter.invokeJavaToolHook(
                        SearchAgent.class.getName(),
                        "prepare",
                        List.of(ToolHookContext.class.getName()),
                        Map.of("name", "search", "kwargs", Map.of("query", "q")));
        assertThat(change)
                .hasSize(2)
                .containsEntry("name", "search")
                .containsEntry("kwargs", Map.of("query", "q!"));
    }
}
