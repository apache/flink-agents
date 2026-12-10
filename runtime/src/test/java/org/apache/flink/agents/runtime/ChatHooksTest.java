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

package org.apache.flink.agents.runtime;

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.hooks.CallRejectedException;
import org.apache.flink.agents.api.hooks.ChatCallArguments;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.HookBinding;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.hooks.FunctionHook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

public class ChatHooksTest {
    public static class Model extends BaseChatModelSetup {
        int calls;
        int opens;
        int closes;
        ChatCallArguments last;

        public Model() {
            super(
                    new ResourceDescriptor(
                            "fixture", Map.of("connection", "server", "model", "fixture")),
                    null);
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of("temperature", 0.1);
        }

        @Override
        public void open() {
            opens++;
        }

        @Override
        public void close() {
            closes++;
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, Map<String, Object> args, Map<String, Object> params) {
            calls++;
            last =
                    ChatCallArguments.builder(messages)
                            .setPromptArgs(args)
                            .setModelParams(params)
                            .build();
            return result(messages.get(0).getText());
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages,
                List<Tool> tools,
                Map<String, Object> params,
                Object schema) {
            calls++;
            last =
                    ChatCallArguments.builder(messages)
                            .setModelParams(params)
                            .setTools(tools)
                            .setOutputSchema(schema)
                            .build();
            return result(messages.get(0).getText());
        }
    }

    static ChatResult result(String text) {
        return new ChatResult(new ChatMessage(MessageRole.ASSISTANT, text));
    }

    static List<ChatMessage> input() {
        return List.of(new ChatMessage(MessageRole.USER, "hello"));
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
        return ctx.withArguments(
                args.toBuilder().setMessages(List.of(ChatMessage.user(text))).build());
    }

    public static ChatHookContext post(ChatHookContext ctx) {
        return ctx.withResult(result(ctx.getResult().getText() + "-post"));
    }

    static HookBinding binding(String target, String point, String hook) {
        return new HookBinding(ResourceType.CHAT_MODEL.getValue(), target, point, List.of(hook));
    }

    private FunctionHook chatHook(String method) throws Exception {
        return FunctionHook.fromMethod(getClass().getMethod(method, ChatHookContext.class));
    }

    private ResourceCache cache(ResourceCache parent, HookBinding... bindings) {
        return new ResourceCache(
                Map.of(), List.of(bindings), getClass().getClassLoader(), parent, null);
    }

    @Test
    void scopedChainsAndShadowingKeepResourceOwnership() throws Exception {
        Model model = new Model();
        ResourceCache root =
                cache(null, binding("m", "pre_chat", "root"), binding("m", "post_chat", "post"));
        root.put("m", ResourceType.CHAT_MODEL, model);
        root.put("root", ResourceType.HOOK, chatHook("root"));
        root.put("post", ResourceType.HOOK, chatHook("post"));
        ResourceCache child = cache(root, binding("m", "pre_chat", "child"));
        child.put("child", ResourceType.HOOK, chatHook("child"));
        BaseChatModelSetup view =
                (BaseChatModelSetup) child.getResource("m", ResourceType.CHAT_MODEL);
        assertThat(view.chat(input(), Map.of(), Map.of()).getText())
                .isEqualTo("hello-root-child-post");
        assertThat(view.getModel()).isEqualTo("fixture");
        assertThat(view.getConnectionName()).isEqualTo("server");
        assertThat(view.getParameters()).containsEntry("temperature", 0.1);
        assertThat(child.getResource("m", ResourceType.CHAT_MODEL)).isSameAs(view);
        assertThat(
                        ((BaseChatModelSetup) root.getResource("m", ResourceType.CHAT_MODEL))
                                .chat(input(), Map.of(), Map.of())
                                .getText())
                .isEqualTo("hello-root-post");
        Model replacement = new Model();
        child.put("m", ResourceType.CHAT_MODEL, replacement);
        assertThat(
                        ((BaseChatModelSetup) child.getResource("m", ResourceType.CHAT_MODEL))
                                .chat(input(), Map.of(), Map.of())
                                .getText())
                .isEqualTo("hello-child");
        child.close();
        assertThat(model.closes).isZero();
        assertThat(replacement.closes).isOne();
        root.close();
        assertThat(model.closes).isOne();
    }

    @Test
    void bothOverloadsRunExactlyOneChain() {
        Model model = new Model();
        AtomicInteger hooks = new AtomicInteger();
        HookedChatModelSetup view =
                new HookedChatModelSetup(
                        model,
                        List.of(
                                ctx -> {
                                    assertThat(ctx.getRequest().getModelName())
                                            .isEqualTo("fixture");
                                    hooks.incrementAndGet();
                                    return ctx;
                                }),
                        List.of());
        view.chat(input(), Map.of("arg", 1), Map.of("model", "override"));
        assertThat(model.last.getModelParams()).containsEntry("model", "override");
        assertThat(model.last.getTools()).isNull();
        view.chat(input(), List.of(), Map.of(), null);
        assertThat(model.last.getTools()).isEmpty();
        Tool tool = mock(Tool.class);
        view.chat(input(), List.of(tool), Map.of(), null);
        assertThat(model.last.getTools().get(0)).isSameAs(tool);
        assertThat(model.calls).isEqualTo(3);
        assertThat(hooks).hasValue(3);
    }

    @Test
    void localHookCanReplaceOutputSchema() {
        Model model = new Model();
        UnaryOperator<ChatHookContext> replaceSchema =
                ctx -> {
                    ChatCallArguments args = ctx.getRequest().getArguments();
                    assertThat(args.getOutputSchema()).isSameAs(String.class);
                    return ctx.withArguments(
                            args.toBuilder().setOutputSchema(Integer.class).build());
                };
        HookedChatModelSetup view =
                new HookedChatModelSetup(model, List.of(replaceSchema), List.of());
        view.chat(input(), List.of(), Map.of(), String.class);
        assertThat(model.last.getOutputSchema()).isSameAs(Integer.class);
    }

    @Test
    void cachedResultRunsPostButRejectionStopsChain() {
        Model model = new Model();
        HookedChatModelSetup cached =
                new HookedChatModelSetup(
                        model,
                        List.of(
                                ctx -> ctx.withResult(result("cached")),
                                ctx -> {
                                    throw new AssertionError();
                                }),
                        List.of(ChatHooksTest::post));
        assertThat(cached.chat(input(), Map.of(), Map.of()).getText()).isEqualTo("cached-post");
        assertThat(model.calls).isZero();
        HookedChatModelSetup rejected =
                new HookedChatModelSetup(
                        model,
                        List.of(ctx -> ctx.reject("denied")),
                        List.of(
                                ctx -> {
                                    throw new AssertionError();
                                }));
        assertThatThrownBy(() -> rejected.chat(input(), Map.of(), Map.of()))
                .isInstanceOf(CallRejectedException.class)
                .hasMessage("denied");
        assertThat(model.calls).isZero();
    }

    @Test
    void postRequestsAreIsolatedAndOnlyResultsFlow() {
        Model model = new Model();
        Map<String, Object> params = new HashMap<>(Map.of("nested", new HashMap<>(Map.of("x", 1))));
        HookedChatModelSetup view =
                new HookedChatModelSetup(
                        model,
                        List.of(),
                        List.of(
                                ctx -> {
                                    ChatCallArguments args = ctx.getRequest().getArguments();
                                    ((Map<String, Object>) args.getModelParams().get("nested"))
                                            .put("x", 2);
                                    return ctx;
                                },
                                ctx -> {
                                    ChatCallArguments args = ctx.getRequest().getArguments();
                                    assertThat(args.getModelParams().get("nested"))
                                            .isEqualTo(Map.of("x", 1));
                                    return ctx;
                                }));
        view.chat(input(), Map.of(), params);
        assertThat(params).isEqualTo(Map.of("nested", Map.of("x", 1)));
    }

    @Test
    void builderPreservesArgumentsAndValidatesTheCompletedCall() {
        ChatCallArguments original =
                ChatCallArguments.builder(input())
                        .setPromptArgs(Map.of("name", "Ada"))
                        .setOutputSchema(String.class)
                        .setModelParam("temperature", 0.5)
                        .build();
        ChatCallArguments.Builder builder = original.toBuilder().setTools(List.of());
        assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
        ChatCallArguments updated =
                builder.setPromptArgs(null).setModelParam("max_tokens", 256).build();

        assertThat(updated.getMessages()).isEqualTo(original.getMessages());
        assertThat(updated.getOutputSchema()).isSameAs(String.class);
        assertThat(updated.getTools()).isEmpty();
        assertThat(updated.getPromptArgs()).isNull();
        assertThat(updated.getModelParams())
                .containsEntry("temperature", 0.5)
                .containsEntry("max_tokens", 256);
        assertThat(original.getModelParams()).doesNotContainKey("max_tokens");
        assertThat(original.getTools()).isNull();
    }

    public static ChatHookContext changeModel(ChatHookContext ctx) {
        return replaceRequest(ctx, "other");
    }

    public static ChatHookContext clearModel(ChatHookContext ctx) {
        return replaceRequest(ctx, null);
    }

    public static ChatHookContext copyRequest(ChatHookContext ctx) {
        return replaceRequest(ctx, ctx.getRequest().getModelName());
    }

    private static ChatHookContext replaceRequest(ChatHookContext ctx, String modelName) {
        return new HookedChatModelSetup.Context(
                ChatCallRequest.of(modelName, ctx.getRequest().getArguments()),
                ctx.getResult(),
                null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"changeModel", "clearModel"})
    void preHookCannotChangeModelName(String method) throws Exception {
        Model model = new Model();
        HookedChatModelSetup view =
                new HookedChatModelSetup(model, List.of(chatHook(method).forChat()), List.of());

        assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of()))
                .isInstanceOf(HookExecutionException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThat(model.calls).isZero();
    }

    @Test
    void postHookCannotReplaceRequestEvenWithTheSameModelName() throws Exception {
        ChatCallRequest request =
                ChatCallRequest.of("fixture", ChatCallArguments.builder(input()).build());
        ChatHookContext context = new HookedChatModelSetup.Context(request, result("ok"), null);
        UnaryOperator<ChatHookContext> hook = chatHook("copyRequest").forChat();
        assertThatThrownBy(() -> hook.apply(context))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid chat context");
    }

    @Test
    void invalidPostAndFailuresPreserveCause() {
        Model model = new Model();
        for (UnaryOperator<ChatHookContext> operation :
                List.<UnaryOperator<ChatHookContext>>of(
                        ctx -> ctx.reject("no"),
                        ctx -> ctx.withArguments(ctx.getRequest().getArguments()))) {
            HookedChatModelSetup view =
                    new HookedChatModelSetup(model, List.of(), List.of(operation));
            assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of()))
                    .isInstanceOf(HookExecutionException.class)
                    .hasCauseInstanceOf(RuntimeException.class);
        }
        IllegalStateException cause = new IllegalStateException("broken");
        HookedChatModelSetup view =
                new HookedChatModelSetup(
                        model,
                        List.of(
                                ctx -> {
                                    throw cause;
                                }),
                        List.of());
        assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of()))
                .isInstanceOf(HookExecutionException.class)
                .hasCause(cause);
    }

    @Test
    void snapshotFailureIsAHookFailureBeforeProviderCall() {
        Model model = new Model();
        HookedChatModelSetup view =
                new HookedChatModelSetup(model, List.of(), List.of(ChatHooksTest::post));
        assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of("extra", new Object())))
                .isInstanceOf(HookExecutionException.class)
                .hasMessageContaining("snapshot");
        assertThat(model.calls).isZero();
    }

    @Test
    void foreignHookRequiresAdapterWhenBindingModel() {
        ResourceCache cache = cache(null, binding("m", "post_chat", "audit"));
        cache.put("m", ResourceType.CHAT_MODEL, new Model());
        cache.put(
                "audit",
                ResourceType.HOOK,
                new FunctionHook(new PythonFunction("example", "audit")));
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
        ResourceCache cache = cache(null, binding("m", "pre_chat", "audit"));
        assertThatThrownBy(cache::validateChatHookTargets)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("target");
    }
}
