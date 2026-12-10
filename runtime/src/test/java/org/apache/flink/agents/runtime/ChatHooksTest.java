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
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.HookBinding;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ChatHooksTest {
    public static class Model extends BaseChatModelSetup {
        int calls;
        int opens;
        int closes;
        ChatCallRequest last;

        public Model() {
            super(new ResourceDescriptor("fixture", Map.of("model", "fixture")), null);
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
            last = new ChatCallRequest("m", messages, args, params, null, null);
            return result(messages.get(0).getText());
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages,
                List<Tool> tools,
                Map<String, Object> params,
                Object schema) {
            calls++;
            last = new ChatCallRequest("m", messages, null, params, tools, schema);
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
        ChatCallRequest r = ctx.getRequest();
        return ctx.withRequest(
                new ChatCallRequest(
                        r.getModelName(),
                        List.of(
                                new ChatMessage(
                                        MessageRole.USER,
                                        r.getMessages().get(0).getText() + "-root")),
                        r.getPromptArgs(),
                        r.getModelParams(),
                        r.getTools(),
                        r.getOutputSchema()));
    }

    public static ChatHookContext child(ChatHookContext ctx) {
        ChatCallRequest r = ctx.getRequest();
        return ctx.withRequest(
                new ChatCallRequest(
                        r.getModelName(),
                        List.of(
                                new ChatMessage(
                                        MessageRole.USER,
                                        r.getMessages().get(0).getText() + "-child")),
                        r.getPromptArgs(),
                        r.getModelParams(),
                        r.getTools(),
                        r.getOutputSchema()));
    }

    public static ChatHookContext post(ChatHookContext ctx) {
        return ctx.withResult(result(ctx.getResult().getText() + "-post"));
    }

    static HookBinding binding(String target, String point, String hook) {
        return new HookBinding(ResourceType.CHAT_MODEL.getValue(), target, point, List.of(hook));
    }

    @Test
    void scopedChainsAndShadowingKeepResourceOwnership() throws Exception {
        Model model = new Model();
        ResourceCache root = new ResourceCache(Map.of());
        root.put("m", ResourceType.CHAT_MODEL, model);
        root.put(
                "root",
                ResourceType.HOOK,
                Hook.fromMethod(getClass().getMethod("root", ChatHookContext.class)));
        root.put(
                "post",
                ResourceType.HOOK,
                Hook.fromMethod(getClass().getMethod("post", ChatHookContext.class)));
        root.configureChatHooks(
                List.of(binding("m", "pre_chat", "root"), binding("m", "post_chat", "post")));
        ResourceCache child = new ResourceCache(Map.of(), getClass().getClassLoader(), root);
        child.put(
                "child",
                ResourceType.HOOK,
                Hook.fromMethod(getClass().getMethod("child", ChatHookContext.class)));
        child.configureChatHooks(List.of(binding("m", "pre_chat", "child")));
        BaseChatModelSetup view =
                (BaseChatModelSetup) child.getResource("m", ResourceType.CHAT_MODEL);
        assertThat(view.chat(input(), Map.of(), Map.of()).getText())
                .isEqualTo("hello-root-child-post");
        assertThat(view.getModel()).isEqualTo("fixture");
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
                        "m",
                        model,
                        List.of(
                                ctx -> {
                                    hooks.incrementAndGet();
                                    return ctx;
                                }),
                        List.of());
        view.chat(input(), Map.of("arg", 1), Map.of("temperature", 0.5));
        assertThat(model.last.getTools()).isNull();
        view.chat(input(), List.of(), Map.of(), null);
        assertThat(model.last.getTools()).isEmpty();
        assertThat(model.calls).isEqualTo(2);
        assertThat(hooks).hasValue(2);
    }

    @Test
    void cachedResultRunsPostButRejectionStopsChain() {
        Model model = new Model();
        HookedChatModelSetup cached =
                new HookedChatModelSetup(
                        "m",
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
                        "m",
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
                        "m",
                        model,
                        List.of(),
                        List.of(
                                ctx -> {
                                    ((Map<String, Object>)
                                                    ctx.getRequest().getModelParams().get("nested"))
                                            .put("x", 2);
                                    return ctx;
                                },
                                ctx -> {
                                    assertThat(
                                                    (Map<?, ?>)
                                                            ctx.getRequest()
                                                                    .getModelParams()
                                                                    .get("nested"))
                                            .isEqualTo(Map.of("x", 1));
                                    return ctx;
                                }));
        view.chat(input(), Map.of(), params);
        assertThat(params).isEqualTo(Map.of("nested", Map.of("x", 1)));
    }

    @Test
    void invalidPostAndFailuresPreserveCause() {
        Model model = new Model();
        for (UnaryOperator<ChatHookContext> operation :
                List.<UnaryOperator<ChatHookContext>>of(
                        ctx -> ctx.reject("no"),
                        ctx -> ctx.withRequest(ctx.getRequest()),
                        ctx -> null)) {
            HookedChatModelSetup view =
                    new HookedChatModelSetup("m", model, List.of(), List.of(operation));
            assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of()))
                    .isInstanceOf(HookExecutionException.class)
                    .hasCauseInstanceOf(RuntimeException.class);
        }
        IllegalStateException cause = new IllegalStateException("broken");
        HookedChatModelSetup view =
                new HookedChatModelSetup(
                        "m",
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
                new HookedChatModelSetup("m", model, List.of(), List.of(ChatHooksTest::post));
        assertThatThrownBy(() -> view.chat(input(), Map.of(), Map.of("extra", new Object())))
                .isInstanceOf(HookExecutionException.class)
                .hasMessageContaining("snapshot");
        assertThat(model.calls).isZero();
    }

    @Test
    void invalidBindingsFailBeforeExecution() {
        ResourceCache cache = new ResourceCache(Map.of());
        assertThatThrownBy(
                        () -> cache.configureChatHooks(List.of(binding("m", "invalid", "audit"))))
                .isInstanceOf(IllegalArgumentException.class);
        cache.configureChatHooks(List.of(binding("m", "pre_chat", "audit")));
        assertThatThrownBy(cache::validateChatHookTargets)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("target");
    }
}
