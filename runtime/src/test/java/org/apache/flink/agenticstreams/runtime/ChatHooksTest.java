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
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.plan.chat.ChatHookChain;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class ChatHooksTest {
    private static ChatCallRequest request(String name) {
        return ChatCallRequest.of(
                name,
                ChatCallArguments.builder(List.of(ChatMessage.user("hello"))).build(),
                null,
                true);
    }

    private static String invoke(ChatHookChain chain, String name) {
        ChatHookContext pre = chain.runPre(request(name));
        ChatCallRequest effective = pre.getRequest();
        String text = effective.getArguments().getMessages().get(0).getText();
        return chain.runPost(effective, new ChatResult(ChatMessage.assistant(text))).getText();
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
            scoped.put("m", ResourceType.CHAT_MODEL, mock(BaseChatModelSetup.class));
            scoped.put("more", ResourceType.CHAT_MODEL, mock(BaseChatModelSetup.class));
            assertThatThrownBy(scoped::validateHookBindings).hasMessageContaining("toolHook");
            scoped.put(
                    "toolHook",
                    ResourceType.HOOK,
                    Hook.fromMethod(getClass().getMethod("toolHook", ToolHookContext.class)));
            scoped.validateHookBindings();
            ChatHookChain chain = scoped.getChatHooks("m");
            assertThat(invoke(chain, "m")).isEqualTo("hello-root-child");
            assertThat(invoke(scoped.getChatHooks("more"), "more")).isEqualTo("hello-root");
            assertThat(scoped.getChatHooks("m")).isSameAs(chain);
            Tool wrapped = (Tool) scoped.getResource("m", ResourceType.TOOL);
            assertThat(wrapped.call(new ToolParameters()).getText()).isEqualTo("from-tool-hook");
            scoped.put("m", ResourceType.CHAT_MODEL, mock(BaseChatModelSetup.class));
            assertThat(scoped.getChatHooks("m")).isNotSameAs(chain);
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
            BaseChatModelSetup model = mock(BaseChatModelSetup.class);
            root.put("m", ResourceType.CHAT_MODEL, model);
            root.put("root", ResourceType.HOOK, chatHook("root"));
            root.put("post", ResourceType.HOOK, chatHook("post"));
            child.put("child", ResourceType.HOOK, chatHook("child"));
            child.put("root", ResourceType.HOOK, chatHook("child"));
            AgentPlan plan = new AgentPlan(new Agent());
            RunnerContextImpl runner =
                    new RunnerContextImpl(null, () -> {}, plan, root, "test", null, false);
            assertThat(invoke(ChatHookChain.resolve(runner, "m"), "m"))
                    .isEqualTo("hello-root-post");
            runner.setResourceScope(new RunnerContextImpl.ResourceScope(plan, child));
            assertThat(child.getResource("m", ResourceType.CHAT_MODEL)).isSameAs(model);
            assertThat(invoke(ChatHookChain.resolve(runner, "m"), "m"))
                    .isEqualTo("hello-root-child-child-post");
            child.put("m", ResourceType.CHAT_MODEL, mock(BaseChatModelSetup.class));
            assertThat(invoke(ChatHookChain.resolve(runner, "m"), "m"))
                    .isEqualTo("hello-child-child");
        }
    }

    @Test
    void cachedMessageContinuesToPostAndRejectionStopsTheChain() {
        UnaryOperator<ChatHookContext> unexpected =
                ctx -> {
                    throw new AssertionError("unexpected hook");
                };
        ChatHookChain cached =
                new ChatHookChain(
                        List.of(
                                ctx -> ctx.setResultMessage(ChatMessage.assistant("hit")),
                                unexpected),
                        List.of(ChatHooksTest::post));
        ChatHookContext pre = cached.runPre(request("m"));
        ChatResult result = cached.runPost(pre.getRequest(), pre.getResult());
        assertThat(result.getText()).isEqualTo("hit-post");
        assertThat(result.getUsage()).isNull();
        ChatHookChain rejected =
                new ChatHookChain(
                        List.of(ctx -> ctx.rejectChatCall("denied"), unexpected),
                        List.of(unexpected));
        assertThatThrownBy(() -> rejected.runPre(request("m")))
                .isInstanceOf(CallRejectedException.class)
                .hasMessageContaining("denied");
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
        ChatHookChain chain =
                new ChatHookChain(
                        List.of(),
                        List.of(
                                ctx -> {
                                    ChatResult observed = ctx.getResult();
                                    ((Map<?, ?>) observed.getMetadata().get("nested")).clear();
                                    observed.getUsage().getPromptTokenDetails().clear();
                                    return ctx.setResultMessage(
                                            ChatMessage.assistant(List.of(original)));
                                },
                                ctx -> {
                                    ChatResult observed = ctx.getResult();
                                    assertThat(observed.getToolCalls()).containsExactly(original);
                                    assertThat(observed.getUsage().getPromptTokenDetails())
                                            .containsEntry("cached", 1L);
                                    assertThat(observed.getMetadata())
                                            .containsEntry("nested", Map.of("value", "safe"));
                                    return ctx.setResultMessage(
                                            ChatMessage.assistant(List.of(replacement)));
                                }));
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
        ChatHookChain chain =
                new ChatHookChain(
                        List.of(
                                ctx -> {
                                    ChatCallArguments args = ctx.getRequest().getArguments();
                                    ((Map<?, ?>) args.getModelParams().get("options")).clear();
                                    return ctx.replaceArguments(
                                            args.toBuilder()
                                                    .setModelName("fast")
                                                    .setToolNames(List.of("search"))
                                                    .build());
                                }),
                        List.of(
                                ctx -> {
                                    ctx.getRequest()
                                            .getArguments()
                                            .getMessages()
                                            .get(0)
                                            .getMetadata()
                                            .put("mutated", true);
                                    return ctx;
                                },
                                ctx -> {
                                    assertThat(
                                                    ctx.getRequest()
                                                            .getArguments()
                                                            .getMessages()
                                                            .get(0)
                                                            .getMetadata())
                                            .doesNotContainKey("mutated");
                                    return ctx;
                                }));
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
    void rejectsInvalidChangesBeforeExecutingTheModel() {
        ChatCallRequest request = ChatCallRequest.of("m", request("m").getArguments(), null, false);
        ChatHookChain disabled =
                new ChatHookChain(
                        List.of(
                                ctx ->
                                        ctx.replaceArguments(
                                                ctx.getRequest().getArguments().toBuilder()
                                                        .setToolNames(List.of("search"))
                                                        .build())),
                        List.of());
        assertThatThrownBy(() -> disabled.runPre(request))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("Tools are disabled for this model attempt");
        ChatHookChain invalid =
                new ChatHookChain(
                        List.of(
                                ctx ->
                                        ctx.replaceArguments(
                                                ctx.getRequest().getArguments().toBuilder()
                                                        .setModelParam("extra", Double.NaN)
                                                        .build())),
                        List.of());
        assertThatThrownBy(() -> invalid.runPre(request))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("modelParams.extra must be finite JSON content");
    }

    @Test
    void postOnlyChainChecksModelParametersBeforeTheCall() {
        ChatCallArguments args =
                request("m").getArguments().toBuilder().setModelParam("extra", Double.NaN).build();
        ChatCallRequest invalid = ChatCallRequest.of("m", args, null, true);
        ChatHookChain chain = new ChatHookChain(List.of(), List.of(ChatHooksTest::post));
        assertThatThrownBy(() -> chain.runPre(invalid))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("modelParams.extra must be finite JSON content");
        assertThat(ChatHookChain.EMPTY.runPre(invalid).getRequest()).isSameAs(invalid);
    }

    @Test
    void invalidPostOperationsAndFailuresPreserveCause() {
        ChatCallRequest request = request("m");
        ChatResult result = new ChatResult(ChatMessage.assistant("ok"));
        for (UnaryOperator<ChatHookContext> invalid :
                List.<UnaryOperator<ChatHookContext>>of(
                        ctx -> ctx.rejectChatCall("late"),
                                ctx -> ctx.replaceArguments(request.getArguments()),
                        ctx -> ctx.setResultMessage(ChatMessage.user("invalid")), ctx -> null)) {
            ChatHookChain chain = new ChatHookChain(List.of(), List.of(invalid));
            assertThatThrownBy(() -> chain.runPost(request, result))
                    .isInstanceOf(HookExecutionException.class)
                    .hasCauseInstanceOf(RuntimeException.class);
        }
        ChatHookChain cancelled =
                new ChatHookChain(
                        List.of(
                                ctx -> {
                                    throw new CancellationException();
                                }),
                        List.of());
        assertThatThrownBy(() -> cancelled.runPre(request))
                .isInstanceOf(CancellationException.class);
    }

    @Test
    void foreignHookRequiresAdapterWhenBindingModel() {
        ResourceCache cache = cache(null, binding("m", ChatHookPoint.POST_CHAT, "audit"));
        cache.put("m", ResourceType.CHAT_MODEL, mock(BaseChatModelSetup.class));
        cache.put("audit", ResourceType.HOOK, new Hook(new PythonFunction("example", "audit")));
        assertThatThrownBy(() -> cache.getChatHooks("m"))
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
