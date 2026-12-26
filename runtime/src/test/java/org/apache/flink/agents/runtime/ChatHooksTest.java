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
import org.apache.flink.agents.api.hooks.HookTarget;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.hooks.Hook;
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
import static org.mockito.Mockito.when;

public class ChatHooksTest {
    public static class Model extends BaseChatModelSetup {
        int calls;
        int opens;
        int closes;
        ChatCallArguments last;
        List<Tool> lastTools;
        Object lastSchema;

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
            lastTools = tools;
            lastSchema = schema;
            return chat(messages, null, params);
        }
    }

    static ChatResult result(String text) {
        return new ChatResult(new ChatMessage(MessageRole.ASSISTANT, text));
    }

    static List<ChatMessage> input() {
        return List.of(new ChatMessage(MessageRole.USER, "hello"));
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
        ctx.setResult(result(ctx.getResult().getText() + "-post"));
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
    void mixedBindingsKeepSameNamedToolAndModelViewsIndependent() throws Exception {
        try (ResourceCache scoped =
                cache(
                        null,
                        new HookBinding(HookTarget.allTools(), "pre_call", List.of("toolHook")),
                        new HookBinding(HookTarget.allChatModels(), "pre_chat", List.of("root")),
                        new HookBinding(
                                HookTarget.chatModelsMatching("m"),
                                "pre_chat",
                                List.of("child")))) {
            scoped.put("root", ResourceType.HOOK, chatHook("root"));
            scoped.put("child", ResourceType.HOOK, chatHook("child"));
            Tool tool = mock(Tool.class);
            when(tool.getMetadata()).thenReturn(new ToolMetadata("m", "Tool", "{}"));
            scoped.put("m", ResourceType.TOOL, tool);
            scoped.put("m", ResourceType.CHAT_MODEL, new Model());
            scoped.put("more", ResourceType.CHAT_MODEL, new Model());
            assertThatThrownBy(scoped::validateHookBindings).hasMessageContaining("toolHook");
            scoped.put(
                    "toolHook",
                    ResourceType.HOOK,
                    Hook.fromMethod(getClass().getMethod("toolHook", ToolHookContext.class)));
            scoped.validateHookBindings();
            BaseChatModelSetup matched =
                    (BaseChatModelSetup) scoped.getResource("m", ResourceType.CHAT_MODEL);
            BaseChatModelSetup other =
                    (BaseChatModelSetup) scoped.getResource("more", ResourceType.CHAT_MODEL);
            assertThat(matched.chat(input(), Map.of(), Map.of()).getText())
                    .isEqualTo("hello-root-child");
            assertThat(other.chat(input(), Map.of(), Map.of()).getText()).isEqualTo("hello-root");

            Tool wrapped = (Tool) scoped.getResource("m", ResourceType.TOOL);
            assertThat(wrapped.call(new ToolParameters()).getText()).isEqualTo("from-tool-hook");
            scoped.put("m", ResourceType.CHAT_MODEL, new Model());
            assertThat(scoped.getResource("m", ResourceType.CHAT_MODEL)).isNotSameAs(matched);
            assertThat(scoped.getResource("m", ResourceType.TOOL)).isSameAs(wrapped);
        }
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
        assertThat(model.last.getPromptArgs()).containsEntry("arg", 1);
        view.chat(input(), List.of(), Map.of(), null);
        assertThat(model.lastTools).isEmpty();
        List<Tool> tools = List.of(mock(Tool.class));
        view.chat(input(), tools, Map.of(), String.class);
        assertThat(model.lastTools).isSameAs(tools);
        assertThat(model.lastSchema).isSameAs(String.class);
        assertThat(model.calls).isEqualTo(3);
        assertThat(hooks).hasValue(3);
    }

    @Test
    void preHookCannotAddPromptArgsToPreparedMessages() {
        Model model = new Model();
        UnaryOperator<ChatHookContext> addPromptArgs =
                ctx ->
                        ctx.replaceArguments(
                                ctx.getRequest().getArguments().toBuilder()
                                        .setPromptArgs(Map.of("name", "Ada"))
                                        .build());
        HookedChatModelSetup view =
                new HookedChatModelSetup(model, List.of(addPromptArgs), List.of());
        assertThatThrownBy(() -> view.chat(input(), List.of(), Map.of(), null))
                .isInstanceOf(HookExecutionException.class)
                .hasMessageContaining("prepared chat request");
        assertThat(model.calls).isZero();
    }

    @Test
    void cachedResultRunsPostButRejectionStopsChain() {
        Model model = new Model();
        HookedChatModelSetup cached =
                new HookedChatModelSetup(
                        model,
                        List.of(
                                ctx -> ctx.setResult(result("cached")),
                                ctx -> {
                                    throw new AssertionError();
                                }),
                        List.of(ChatHooksTest::post));
        assertThat(cached.chat(input(), Map.of(), Map.of()).getText()).isEqualTo("cached-post");
        assertThat(model.calls).isZero();
        HookedChatModelSetup rejected =
                new HookedChatModelSetup(
                        model,
                        List.of(ctx -> ctx.rejectChatCall("denied")),
                        List.of(
                                ctx -> {
                                    throw new AssertionError();
                                }));
        assertThatThrownBy(() -> rejected.chat(input(), Map.of(), Map.of()))
                .isInstanceOf(CallRejectedException.class)
                .hasMessage("denied");
        assertThat(model.calls).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preHooksShareACopyOfTheCallerArguments(boolean reject) {
        Model model = new Model();
        List<ChatMessage> messages = input();
        Map<String, Object> prompt = Map.of("user", new HashMap<>(Map.of("id", 1)));
        Map<String, Object> params = Map.of("options", new HashMap<>(Map.of("x", 2)));
        UnaryOperator<ChatHookContext> mutate =
                ctx -> {
                    ChatCallArguments args = ctx.getRequest().getArguments();
                    args.getMessages().get(0).getMetadata().put("seen", true);
                    ((Map<?, ?>) args.getPromptArgs().get("user")).clear();
                    ((Map<?, ?>) args.getModelParams().get("options")).clear();
                    return ctx;
                };
        UnaryOperator<ChatHookContext> check =
                ctx -> {
                    assertModified(ctx.getRequest().getArguments());
                    return reject ? ctx.rejectChatCall("denied") : ctx;
                };
        HookedChatModelSetup view =
                new HookedChatModelSetup(model, List.of(mutate, check), List.of());
        if (reject) {
            assertThatThrownBy(() -> view.chat(messages, prompt, params))
                    .isInstanceOf(CallRejectedException.class);
            assertThat(model.calls).isZero();
        } else {
            view.chat(messages, prompt, params);
            assertModified(model.last);
        }
        assertThat(messages.get(0).getMetadata()).isEmpty();
        assertThat(prompt).containsEntry("user", Map.of("id", 1));
        assertThat(params).containsEntry("options", Map.of("x", 2));
    }

    private static void assertModified(ChatCallArguments args) {
        assertThat(args.getMessages().get(0).getMetadata()).containsEntry("seen", true);
        assertThat(args.getPromptArgs()).containsEntry("user", Map.of());
        assertThat(args.getModelParams()).containsEntry("options", Map.of());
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

    @ParameterizedTest
    @ValueSource(strings = {"messages", "prompt_args", "tools", "output_schema"})
    void preHookCannotSetReservedModelParameters(String name) {
        Model model = new Model();
        UnaryOperator<ChatHookContext> inject =
                ctx ->
                        ctx.replaceArguments(
                                ctx.getRequest().getArguments().toBuilder()
                                        .setModelParam(name, null)
                                        .build());
        HookedChatModelSetup view = new HookedChatModelSetup(model, List.of(inject), List.of());

        assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of()))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("Chat hook modelParams cannot contain " + name);
        assertThat(model.calls).isZero();
    }

    @Test
    void toBuilderPreservesUnchangedArguments() {
        ChatCallArguments original =
                ChatCallArguments.builder(input())
                        .setPromptArgs(Map.of("name", "Ada"))
                        .setModelParam("temperature", 0.5)
                        .build();
        ChatCallArguments updated = original.toBuilder().setModelParam("max_tokens", 256).build();

        assertThat(updated.getMessages()).isEqualTo(original.getMessages());
        assertThat(updated.getPromptArgs()).isEqualTo(original.getPromptArgs());
        assertThat(updated.getModelParams())
                .containsEntry("temperature", 0.5)
                .containsEntry("max_tokens", 256);
        assertThat(original.getModelParams()).doesNotContainKey("max_tokens");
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
        HookedChatModelSetup view =
                new HookedChatModelSetup(
                        new Model(), List.of(), List.of(chatHook("copyRequest").forChat()));
        assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of()))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("A chat hook must return the supplied context");
    }

    @Test
    void invalidPostAndFailuresPreserveCause() {
        Model model = new Model();
        for (UnaryOperator<ChatHookContext> operation :
                List.<UnaryOperator<ChatHookContext>>of(
                        ctx -> ctx.rejectChatCall("no"),
                        ctx -> ctx.replaceArguments(ctx.getRequest().getArguments()))) {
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidJsonFailsBeforeHooksAndModel(boolean pre) {
        Model model = new Model();
        UnaryOperator<ChatHookContext> unexpected =
                ctx -> {
                    throw new AssertionError("Unexpected hook");
                };
        HookedChatModelSetup view =
                new HookedChatModelSetup(
                        model,
                        pre ? List.of(unexpected) : List.of(),
                        pre ? List.of() : List.of(unexpected));
        assertThatThrownBy(() -> view.chat(input(), Map.of("value", new Object()), Map.of()))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("promptArgs.value must be finite JSON content");
        assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of("extra", Double.NaN)))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("modelParams.extra must be finite JSON content");
        assertThat(model.calls).isZero();
    }

    @Test
    void preHookCannotPassInvalidJsonToModelWithoutPostHooks() {
        Model model = new Model();
        UnaryOperator<ChatHookContext> invalid =
                ctx ->
                        ctx.replaceArguments(
                                ctx.getRequest().getArguments().toBuilder()
                                        .setModelParams(Map.of("extra", Double.NaN))
                                        .build());
        HookedChatModelSetup view = new HookedChatModelSetup(model, List.of(invalid), List.of());
        assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of()))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("modelParams.extra must be finite JSON content");
        assertThat(model.calls).isZero();
    }

    @Test
    void foreignHookRequiresAdapterWhenBindingModel() {
        ResourceCache cache = cache(null, binding("m", "post_chat", "audit"));
        cache.put("m", ResourceType.CHAT_MODEL, new Model());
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
        ResourceCache cache = cache(null, binding("m", "pre_chat", "audit"));
        assertThatThrownBy(cache::validateHookBindings)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown chat model hook target: m");
    }
}
