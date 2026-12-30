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
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.TestingChatSetup;
import org.apache.flink.agenticstreams.api.hooks.CallRejectedException;
import org.apache.flink.agenticstreams.api.hooks.ChatCallArguments;
import org.apache.flink.agenticstreams.api.hooks.ChatCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.hooks.HookExecutionException;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.plan.chat.ChatToolResolver;
import org.apache.flink.agenticstreams.plan.chat.HookedChatModelSetup;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain.NamedHook;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ChatHooksTest {
    private static ChatCallRequest request(String name) {
        return ChatCallRequest.of(
                name,
                ChatCallArguments.builder(List.of(ChatMessage.user("hello"))).build(),
                null,
                true);
    }

    private static BaseChatModelSetup echo() {
        return new TestingChatSetup(
                new ResourceDescriptor("fixture", Map.of("connection", "c", "model", "default")),
                null) {
            @Override
            public ChatResult chat(ChatRequest request) {
                List<ChatMessage> messages = request.getMessages();
                List<Tool> tools = request.getTools();
                String text =
                        tools.isEmpty() ? messages.get(0).getText() : tools.get(0).getDescription();
                return new ChatResult(ChatMessage.assistant(text));
            }
        };
    }

    private static String invoke(BaseChatModelSetup setup) {
        return setup.chat(
                        ChatRequest.builder().messages(List.of(ChatMessage.user("hello"))).build())
                .getText();
    }

    public static ToolHookContext toolHook(ToolHookContext ctx) {
        return ctx.setResult(ToolResponse.text("from-tool-hook"));
    }

    public static ChatHookContext root(ChatHookContext ctx) {
        return append(ctx, "-root");
    }

    public static ChatHookContext child(ChatHookContext ctx) {
        return append(ctx, "-child");
    }

    private static ChatHookContext append(ChatHookContext ctx, String suffix) {
        ChatCallArguments args = ctx.getRequest().getArguments();
        String text = args.getMessages().get(0).getText() + suffix;
        return ctx.replaceArguments(
                args.toBuilder().setMessages(List.of(ChatMessage.user(text))).build());
    }

    public static ChatHookContext post(ChatHookContext ctx) {
        ctx.setResultMessage(ChatMessage.assistant(ctx.getResult().getText() + "-post"));
        return ctx;
    }

    static HookBinding binding(String target, String point, String hook) {
        return new HookBinding(HookTarget.chatModels(List.of(target)), point, List.of(hook));
    }

    private Hook chatHook(String method) throws Exception {
        return Hook.fromMethod(getClass().getMethod(method, ChatHookContext.class));
    }

    private ResourceCache cache(ResourceCache parent, HookBinding... bindings) {
        return new ResourceCache(
                Map.of(), List.of(bindings), getClass().getClassLoader(), parent, null);
    }

    public static ChatHookContext chooseModel(ChatHookContext ctx) {
        ChatCallArguments args = ctx.getRequest().getArguments();
        assertThat(ctx.getRequest().getSetupName()).isEqualTo("m");
        assertThat(args.getModelParams()).containsOnlyKeys("temperature");
        assertThat(args.getMessages().get(0).getText()).isEqualTo("rendered");
        return ctx.replaceArguments(
                args.toBuilder()
                        .setModelName(args.getModelName() + "-selected")
                        .setModelParam("temperature", 0)
                        .build());
    }

    @Test
    void directCallsUseTheRequestedModelAndPerCallOverrides() throws Exception {
        BaseChatModelSetup model =
                new TestingChatSetup(
                        new ResourceDescriptor(
                                "fixture", Map.of("connection", "c", "model", "default")),
                        null) {
                    @Override
                    public List<ChatMessage> renderPrompt(
                            List<ChatMessage> messages, Map<String, Object> promptArgs) {
                        return List.of(ChatMessage.system((String) promptArgs.get("prompt")));
                    }

                    @Override
                    public ChatResult chat(ChatRequest request) {
                        Map<String, Object> params = request.getModelParams();
                        assertThat(params).containsEntry("temperature", 0);
                        return new ChatResult(ChatMessage.assistant((String) params.get("model")));
                    }
                };
        try (ResourceCache cache =
                cache(
                        null,
                        binding("m", ChatHookPoint.PRE_CHAT, "choose"),
                        binding("m", ChatHookPoint.POST_CHAT, "post"))) {
            cache.put("choose", ResourceType.HOOK, chatHook("chooseModel"));
            cache.put("post", ResourceType.HOOK, chatHook("post"));
            cache.put("m", ResourceType.CHAT_MODEL, model);
            BaseChatModelSetup plain = echo();
            cache.put("plain", ResourceType.CHAT_MODEL, plain);
            assertThat(cache.getResource("plain", ResourceType.CHAT_MODEL)).isSameAs(plain);
            BaseChatModelSetup view =
                    (BaseChatModelSetup) cache.getResource("m", ResourceType.CHAT_MODEL);
            Map<String, Object> prompt = Map.of("prompt", "rendered");
            assertThat(
                            view.chat(
                                            ChatRequest.builder()
                                                    .messages(List.of())
                                                    .promptArgs(prompt)
                                                    .modelParams(
                                                            Map.of(
                                                                    "model",
                                                                    "override",
                                                                    "temperature",
                                                                    1))
                                                    .build())
                                    .getText())
                    .isEqualTo("override-selected-post");
            assertThat(
                            view.chat(
                                            ChatRequest.builder()
                                                    .messages(List.of())
                                                    .promptArgs(prompt)
                                                    .modelParams(Map.of("temperature", 1))
                                                    .build())
                                    .getText())
                    .isEqualTo("default-selected-post");
            assertThat(view.getModel()).isEqualTo("default");
        }
    }

    public static ChatHookContext selectLookup(ChatHookContext ctx) {
        ctx.tryReplaceToolNames(List.of("lookup"));
        return ctx;
    }

    @Test
    void inheritedHooksUseChildToolsAndPreserveExplicitTools() throws Exception {
        try (ResourceCache root = cache(null, binding("m", ChatHookPoint.PRE_CHAT, "select"));
                ResourceCache child = cache(root)) {
            BaseChatModelSetup model = echo();
            root.put("m", ResourceType.CHAT_MODEL, model);
            root.put("select", ResourceType.HOOK, chatHook("selectLookup"));
            Tool local = mock(Tool.class);
            when(local.getName()).thenReturn("lookup");
            when(local.getDescription()).thenReturn("local");
            child.put("lookup", ResourceType.TOOL, local);
            BaseChatModelSetup view =
                    (BaseChatModelSetup) child.getResource("m", ResourceType.CHAT_MODEL);
            assertThat(invoke(view)).isEqualTo("local");

            Tool supplied = mock(Tool.class);
            when(supplied.getName()).thenReturn("lookup");
            when(supplied.getDescription()).thenReturn("supplied");
            ChatRequest.Builder request =
                    ChatRequest.builder()
                            .messages(List.of(ChatMessage.user("hello")))
                            .promptArgs(null);
            assertThat(view.chat(request.tools(List.of(supplied)).build()).getText())
                    .isEqualTo("supplied");
            assertThat(view.chat(request.tools(List.of()).build()).getText()).isEqualTo("hello");

            JavaResourceAdapter bridge =
                    new JavaResourceAdapter(
                            child.getResourceContext(), getClass().getClassLoader());
            assertThat(bridge.getResource("m", ResourceType.CHAT_MODEL.getValue())).isSameAs(model);
        }
    }

    @Test
    void sameNamedToolAndModelHaveIndependentCaches() throws Exception {
        try (ResourceCache scoped =
                cache(
                        null,
                        new HookBinding(
                                HookTarget.allTools(), ToolHookPoint.PRE_CALL, List.of("toolHook")),
                        new HookBinding(
                                HookTarget.allChatModels(),
                                ChatHookPoint.PRE_CHAT,
                                List.of("root")),
                        new HookBinding(
                                HookTarget.chatModelsMatching("m"),
                                ChatHookPoint.PRE_CHAT,
                                List.of("child")))) {
            scoped.put("root", ResourceType.HOOK, chatHook("root"));
            scoped.put("child", ResourceType.HOOK, chatHook("child"));
            Tool tool = mock(Tool.class);
            when(tool.getMetadata()).thenReturn(new ToolMetadata("m", "Tool", "{}"));
            scoped.put("m", ResourceType.TOOL, tool);
            scoped.put("m", ResourceType.CHAT_MODEL, echo());
            scoped.put("more", ResourceType.CHAT_MODEL, echo());
            assertThatThrownBy(scoped::validateHookBindings).hasMessageContaining("toolHook");
            scoped.put(
                    "toolHook",
                    ResourceType.HOOK,
                    Hook.fromMethod(getClass().getMethod("toolHook", ToolHookContext.class)));
            scoped.validateHookBindings();
            BaseChatModelSetup setup =
                    (BaseChatModelSetup) scoped.getResource("m", ResourceType.CHAT_MODEL);
            assertThat(invoke(setup)).isEqualTo("hello-root-child");
            assertThat(
                            invoke(
                                    (BaseChatModelSetup)
                                            scoped.getResource("more", ResourceType.CHAT_MODEL)))
                    .isEqualTo("hello-root");
            assertThat(scoped.getResource("m", ResourceType.CHAT_MODEL)).isSameAs(setup);
            Tool wrapped = (Tool) scoped.getResource("m", ResourceType.TOOL);
            assertThat(wrapped.call(new ToolParameters()).getText()).isEqualTo("from-tool-hook");
            scoped.put("m", ResourceType.CHAT_MODEL, echo());
            assertThat(scoped.getResource("m", ResourceType.CHAT_MODEL)).isNotSameAs(setup);
            assertThat(scoped.getResource("m", ResourceType.TOOL)).isSameAs(wrapped);
        }
    }

    @Test
    void activeScopeInheritsHooksUntilItShadowsTheSetup() throws Exception {
        try (ResourceCache root =
                        cache(
                                null,
                                binding("m", ChatHookPoint.PRE_CHAT, "root"),
                                binding("m", ChatHookPoint.POST_CHAT, "post"));
                ResourceCache child =
                        cache(
                                root,
                                new HookBinding(
                                        HookTarget.chatModels(List.of("m")),
                                        ChatHookPoint.PRE_CHAT,
                                        List.of("child", "child")))) {
            BaseChatModelSetup model = echo();
            root.put("m", ResourceType.CHAT_MODEL, model);
            root.put("root", ResourceType.HOOK, chatHook("root"));
            root.put("post", ResourceType.HOOK, chatHook("post"));
            child.put("child", ResourceType.HOOK, chatHook("child"));
            child.put("root", ResourceType.HOOK, chatHook("child"));
            AgentPlan plan = new AgentPlan(new Agent());
            RunnerContextImpl runner =
                    new RunnerContextImpl(
                            mock(FlinkAgentsMetricGroupImpl.class),
                            () -> {},
                            plan,
                            root,
                            "test",
                            null,
                            false);
            assertThat(
                            invoke(
                                    (BaseChatModelSetup)
                                            runner.getResource("m", ResourceType.CHAT_MODEL)))
                    .isEqualTo("hello-root-post");
            runner.setResourceScope(new RunnerContextImpl.ResourceScope(plan, child));
            assertThat(
                            ((HookedChatModelSetup) child.getResource("m", ResourceType.CHAT_MODEL))
                                    .getDelegate())
                    .isSameAs(model);
            assertThat(
                            invoke(
                                    (BaseChatModelSetup)
                                            runner.getResource("m", ResourceType.CHAT_MODEL)))
                    .isEqualTo("hello-root-child-child-post");
            child.put("m", ResourceType.CHAT_MODEL, echo());
            assertThat(
                            invoke(
                                    (BaseChatModelSetup)
                                            runner.getResource("m", ResourceType.CHAT_MODEL)))
                    .isEqualTo("hello-child-child");
        }
    }

    public static ChatHookContext fail(ChatHookContext ctx) {
        throw new IllegalArgumentException("invalid temperature");
    }

    @Test
    void reportsTheFailingHookByRegistrationName() throws Exception {
        try (ResourceCache scoped = cache(null, binding("m", ChatHookPoint.PRE_CHAT, "audit"))) {
            scoped.put("audit", ResourceType.HOOK, chatHook("fail"));
            scoped.put("m", ResourceType.CHAT_MODEL, echo());
            assertThatThrownBy(
                            () ->
                                    invoke(
                                            (BaseChatModelSetup)
                                                    scoped.getResource(
                                                            "m", ResourceType.CHAT_MODEL)))
                    .isInstanceOf(HookExecutionException.class)
                    .hasMessage("Hook 'audit' failed for model m")
                    .hasRootCauseMessage("invalid temperature");
        }
    }

    @Test
    void directChatSkipsProviderOnCacheHitOrRejection() throws Exception {
        BaseChatModelSetup model = spy(echo());
        ResourceContext scope = mock(ResourceContext.class);
        ChatToolResolver resolver = new ChatToolResolver(scope, "lookup"::equals, null);
        NamedHook unexpected =
                new NamedHook(
                        "unexpected",
                        ctx -> {
                            throw new AssertionError("unexpected hook");
                        });
        ChatHookChain cached =
                new ChatHookChain(
                        List.of(
                                new NamedHook("select", ChatHooksTest::selectLookup),
                                new NamedHook(
                                        "cache",
                                        ctx -> ctx.setResultMessage(ChatMessage.assistant("hit"))),
                                unexpected),
                        List.of(new NamedHook("post", ChatHooksTest::post)));
        ChatResult result =
                new HookedChatModelSetup("m", model, cached, resolver)
                        .chat(
                                ChatRequest.builder()
                                        .messages(List.of(ChatMessage.user("hello")))
                                        .build());
        assertThat(result.getText()).isEqualTo("hit-post");
        assertThat(result.getUsage()).isNull();

        ChatToolResolver missing = new ChatToolResolver(scope, name -> false, null);
        assertThatThrownBy(() -> invoke(new HookedChatModelSetup("m", model, cached, missing)))
                .isInstanceOf(HookExecutionException.class)
                .hasMessageContaining("Unknown tool selected by chat hook: lookup");
        verify(scope, never()).getResource("lookup", ResourceType.TOOL);

        ChatHookChain rejected =
                new ChatHookChain(
                        List.of(
                                new NamedHook("reject", ctx -> ctx.rejectChatCall("denied")),
                                unexpected),
                        List.of(unexpected));
        assertThatThrownBy(() -> invoke(new HookedChatModelSetup("m", model, rejected, resolver)))
                .isInstanceOf(CallRejectedException.class)
                .hasMessageContaining("denied");
        verify(model, never()).chat(any(ChatRequest.class));
    }

    @Test
    void postHooksCanReplaceOnlyTheMessage() {
        ToolCallBlock original = new ToolCallBlock("call", "search", Map.of("query", " Flink "));
        ToolCallBlock replacement = new ToolCallBlock("call", "search", Map.of("query", "Flink"));
        TokenUsage usage = new TokenUsage(2L, 3L, Map.of("cached", 1L), null);
        ChatResult result =
                new ChatResult(
                        ChatMessage.assistant("answer"),
                        "fast",
                        "id",
                        usage,
                        "length",
                        Map.of("nested", Map.of("value", "safe")));
        NamedHook updateHook =
                new NamedHook(
                        "update",
                        ctx -> {
                            ChatResult observed = ctx.getResult();
                            ((Map<?, ?>) observed.getMetadata().get("nested")).clear();
                            observed.getUsage().getPromptTokenDetails().clear();
                            return ctx.setResultMessage(ChatMessage.assistant(List.of(original)));
                        });
        NamedHook checkHook =
                new NamedHook(
                        "check",
                        ctx -> {
                            ChatResult observed = ctx.getResult();
                            assertThat(observed.getToolCalls()).containsExactly(original);
                            assertThat(observed.getUsage().getPromptTokenDetails())
                                    .containsEntry("cached", 1L);
                            assertThat(observed.getMetadata())
                                    .containsEntry("nested", Map.of("value", "safe"));
                            return ctx.setResultMessage(
                                    ChatMessage.assistant(List.of(replacement)));
                        });
        ChatHookChain chain = new ChatHookChain(List.of(), List.of(updateHook, checkHook));
        ChatResult updated = chain.runPost(request("m"), result);
        assertThat(updated.getToolCalls()).containsExactly(replacement);
        assertThat(updated.getModel()).isEqualTo("fast");
        assertThat(updated.getResponseId()).isEqualTo("id");
        assertThat(updated.getFinishReason()).isEqualTo("length");
        assertThat(updated.getUsage()).isEqualTo(usage);
        assertThat(result.getText()).isEqualTo("answer");
    }

    @Test
    void requestChangesAreScopedToTheAttemptAndPostReadsAreIsolated() {
        ChatCallRequest original =
                ChatCallRequest.of(
                        "m",
                        request("m").getArguments().toBuilder()
                                .setModelParam("options", Map.of("k", "v"))
                                .build(),
                        String.class,
                        true);
        NamedHook changeHook =
                new NamedHook(
                        "change",
                        ctx -> {
                            ChatCallArguments args = ctx.getRequest().getArguments();
                            ((Map<?, ?>) args.getModelParams().get("options")).clear();
                            return ctx.replaceArguments(
                                    args.toBuilder()
                                            .setModelName("fast")
                                            .setToolNames(List.of("search"))
                                            .build());
                        });
        NamedHook mutateHook =
                new NamedHook(
                        "mutate",
                        ctx -> {
                            ctx.getRequest()
                                    .getArguments()
                                    .getMessages()
                                    .get(0)
                                    .getMetadata()
                                    .put("mutated", true);
                            return ctx;
                        });
        NamedHook checkHook =
                new NamedHook(
                        "check",
                        ctx -> {
                            assertThat(
                                            ctx.getRequest()
                                                    .getArguments()
                                                    .getMessages()
                                                    .get(0)
                                                    .getMetadata())
                                    .doesNotContainKey("mutated");
                            return ctx;
                        });
        ChatHookChain chain =
                new ChatHookChain(List.of(changeHook), List.of(mutateHook, checkHook));
        ChatCallRequest effective = chain.runPre(original).getRequest();
        assertThat(effective.getSetupName()).isEqualTo("m");
        assertThat(effective.getOutputSchema()).isSameAs(String.class);
        assertThat(effective.getArguments().getModelName()).isEqualTo("fast");
        assertThat(effective.getArguments().getToolNames()).containsExactly("search");
        assertThat(effective.getArguments().getModelParams()).containsEntry("options", Map.of());
        assertThat(original.getArguments().getModelParams())
                .containsEntry("options", Map.of("k", "v"));
        chain.runPost(effective, new ChatResult(ChatMessage.assistant("ok")));
    }

    @Test
    void disabledToolsDoNotBlockOtherArgumentChanges() {
        ChatCallRequest request = ChatCallRequest.of("m", request("m").getArguments(), null, false);
        NamedHook update =
                new NamedHook(
                        "update",
                        ctx -> {
                            assertThat(ctx.tryReplaceToolNames(List.of("search"))).isFalse();
                            assertThat(ctx.tryReplaceToolNames(List.of())).isTrue();
                            return ctx.replaceArguments(
                                    ctx.getRequest().getArguments().toBuilder()
                                            .setModelName("fast")
                                            .setToolNames(List.of("search"))
                                            .build());
                        });
        ChatHookChain chain = new ChatHookChain(List.of(update), List.of());
        ChatCallArguments effective = chain.runPre(request).getRequest().getArguments();
        assertThat(effective.getToolNames()).isEmpty();
        assertThat(effective.getModelName()).isEqualTo("fast");
    }

    @Test
    void invalidPostOperationsAndFailuresPreserveCause() {
        ChatCallRequest request = request("m");
        ChatResult result = new ChatResult(ChatMessage.assistant("ok"));
        for (UnaryOperator<ChatHookContext> invalid :
                List.<UnaryOperator<ChatHookContext>>of(
                        ctx -> ctx.rejectChatCall("late"),
                        ctx -> ctx.replaceArguments(request.getArguments()),
                        ChatHooksTest::selectLookup,
                        ctx -> ctx.setResultMessage(ChatMessage.user("invalid")),
                        ctx -> null)) {
            ChatHookChain chain =
                    new ChatHookChain(List.of(), List.of(new NamedHook("invalid", invalid)));
            assertThatThrownBy(() -> chain.runPost(request, result))
                    .isInstanceOf(HookExecutionException.class)
                    .hasMessage("Hook 'invalid' failed for model m")
                    .hasCauseInstanceOf(RuntimeException.class);
        }
        ChatHookChain cancelled =
                new ChatHookChain(
                        List.of(
                                new NamedHook(
                                        "cancel",
                                        ctx -> {
                                            throw new CancellationException();
                                        })),
                        List.of());
        assertThatThrownBy(() -> cancelled.runPre(request))
                .isInstanceOf(CancellationException.class);
    }

    @Test
    void foreignHookRequiresAdapterWhenBindingModel() {
        ResourceCache cache = cache(null, binding("m", ChatHookPoint.POST_CHAT, "audit"));
        cache.put("m", ResourceType.CHAT_MODEL, echo());
        cache.put("audit", ResourceType.HOOK, new Hook(new PythonFunction("example", "audit")));
        assertThatThrownBy(() -> cache.getResource("m", ResourceType.CHAT_MODEL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Python chat hook needs a Python runtime");
    }

    @Test
    void rejectsUnsupportedChatHookPointAtInitialization() {
        assertThatThrownBy(() -> cache(null, binding("model", "pre-chat", "audit")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pre-chat")
                .hasMessageContaining("model");
    }

    @Test
    void unknownChatHookTargetFailsValidation() {
        ResourceCache cache = cache(null, binding("m", ChatHookPoint.PRE_CHAT, "audit"));
        assertThatThrownBy(cache::validateHookBindings)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown chat model hook target: m");
    }
}
