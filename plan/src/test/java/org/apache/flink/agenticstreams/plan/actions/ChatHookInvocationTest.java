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

package org.apache.flink.agenticstreams.plan.actions;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.hooks.CallRejectedException;
import org.apache.flink.agenticstreams.api.hooks.HookExecutionException;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;
import org.apache.flink.agenticstreams.plan.ChatFixtures;
import org.apache.flink.agenticstreams.plan.actions.ChatModelActionRoutingTest.FakeChatModel;
import org.apache.flink.agenticstreams.plan.actions.ChatModelActionRoutingTest.FakeRunnerContext;
import org.apache.flink.agenticstreams.plan.chat.ChatToolResolver;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.routing.ModelRouter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.apache.flink.agenticstreams.plan.ChatFixtures.namedHooks;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exercise chat hooks through the durable, retrying model invocation path. */
class ChatHookInvocationTest {
    private final UUID id = UUID.randomUUID();
    private final List<String> steps = new ArrayList<>();

    private Object invoke(FakeRunnerContext ctx) throws Exception {
        ReActLoopBudgetUtils.saveBudgetState(
                ctx.getSensoryMemory(), id, Map.of("tokens_left", 100L));
        return ChatModelInvoker.chatWithRetries(
                        id,
                        "m",
                        "chat",
                        List.of(ChatMessage.user("question")),
                        Map.of(),
                        Map.class,
                        ctx,
                        2,
                        0L)
                .structuredOutput;
    }

    static FakeRunnerContext replayingContext(
            ModelRouter router, boolean interruptBeforeConversion) {
        ObjectMapper mapper = JacksonMapperFactory.builder().build();
        return new FakeRunnerContext(router) {
            boolean interrupt = interruptBeforeConversion;

            @Override
            public <T> T durableExecute(DurableCallable<T> call) throws Exception {
                if (interrupt && call.getId().endsWith(":final")) {
                    interrupt = false;
                    throw new IOException("restart before conversion");
                }
                if (durableStore.containsKey(call.getId())) {
                    return super.durableExecute(call);
                }
                T result = super.durableExecute(call);
                durableStore.put(
                        call.getId(),
                        mapper.readValue(mapper.writeValueAsBytes(result), call.getResultClass()));
                return result;
            }
        }.withSyncChat();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resumesNativeConversionWithEffectiveRequestAndReplaysBothCalls(boolean hasPost)
            throws Exception {
        FakeRunnerContext ctx = replayingContext(null, true);
        ctx.register(
                "m",
                new FakeChatModel() {
                    @Override
                    public boolean willApplyNativeStructuredOutput(
                            Object schema, Map<String, Object> overrides) {
                        return "fast".equals(overrides.get("model"));
                    }

                    @Override
                    public ChatResult chat(ChatRequest request) {
                        List<ChatMessage> messages = request.getMessages();
                        Map<String, Object> params = request.getModelParams();
                        Object schema = request.getOutputSchema();
                        steps.add(schema == null ? "draft" : "convert");
                        assertThat(params)
                                .containsEntry("model", "fast")
                                .containsEntry("options", Map.of("temperature", 0));
                        ((Map<?, ?>) params.get("options")).clear();
                        assertThat(request.getPromptArgs()).isNull();
                        if (schema == null) {
                            assertThat(messages.get(0).getText()).contains("every required field");
                            assertThat(messages.get(1).getText()).isEqualTo("edited");
                        } else {
                            assertThat(messages.get(0).getText()).contains("draft");
                        }
                        String converted = hasPost ? "converted" : "{\"answer\":42}";
                        return ChatFixtures.response(
                                schema == null ? "draft" : converted,
                                Map.of("promptTokens", 3L, "completionTokens", 2L));
                    }
                });
        ctx.hooks.put(
                "m",
                new ChatHookChain(
                        namedHooks(
                                c -> {
                                    steps.add("pre");
                                    return c.replaceArguments(
                                            c.getRequest().getArguments().toBuilder()
                                                    .setMessages(
                                                            List.of(ChatMessage.user("edited")))
                                                    .setModelName("fast")
                                                    .setModelParam(
                                                            "options", Map.of("temperature", 0))
                                                    .build());
                                }),
                        !hasPost
                                ? List.of()
                                : namedHooks(
                                        c -> {
                                            steps.add("post");
                                            assertThat(
                                                            c.getRequest()
                                                                    .getArguments()
                                                                    .getMessages()
                                                                    .get(0)
                                                                    .getText())
                                                    .isEqualTo("edited");
                                            assertThat(c.getResult().getText())
                                                    .isEqualTo("converted");
                                            return c.setResultMessage(
                                                    ChatMessage.assistant("{\"answer\":42}"));
                                        })));
        assertThrows(IOException.class, () -> invoke(ctx));
        ChatModelInvoker.InvocationOutcome saved =
                (ChatModelInvoker.InvocationOutcome) ctx.durableStore.get("chat");
        assertThat(saved.pendingFinalization.messages != null).isEqualTo(hasPost);
        for (int i = 0; i < 2; i++) {
            assertThat(invoke(ctx)).isEqualTo(Map.of("answer", 42));
            assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), id))
                    .containsEntry("tokens_left", 90L);
        }
        assertThat(ctx.tracedModels).containsOnly("fast");
        assertThat(steps)
                .containsExactlyElementsOf(
                        hasPost
                                ? List.of("pre", "draft", "convert", "post")
                                : List.of("pre", "draft", "convert"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void skillDiscoveryFollowsFinalToolSelection(boolean restore) throws Exception {
        Tool loadSkill = mock(Tool.class);
        when(loadSkill.getName()).thenReturn(Skills.LOAD_SKILL_TOOL);
        List<String> selected = restore ? List.of(Skills.LOAD_SKILL_TOOL) : List.of();
        class Candidate extends FakeChatModel {
            Candidate() {
                skills = List.of("example");
                skillDiscoveryPrompt = "Available skills";
                toolNames.add(Skills.LOAD_SKILL_TOOL);
                tools.add(loadSkill);
                withNativeStructuredOutput();
            }

            @Override
            public ChatResult chat(ChatRequest request) {
                List<Tool> tools = request.getTools();
                Object schema = request.getOutputSchema();
                if (schema != null) {
                    assertThat(tools).isEmpty();
                    return ChatFixtures.response("{\"answer\":42}");
                }
                assertThat(tools).isEqualTo(restore ? List.of(loadSkill) : List.of());
                List<ChatMessage> messages = request.getMessages();
                assertThat(messages.get(0).getText()).contains("every required field");
                assertThat(messages.subList(1, messages.size()))
                        .extracting(ChatMessage::getText)
                        .containsExactlyElementsOf(
                                restore
                                        ? List.of("Available skills", "question")
                                        : List.of("question"));
                return ChatFixtures.response("draft");
            }
        }
        FakeRunnerContext ctx = new FakeRunnerContext(null).register("m", new Candidate());
        ctx.hooks.put(
                "m",
                new ChatHookChain(
                        namedHooks(
                                c -> {
                                    assertThat(c.getRequest().getArguments().getToolNames())
                                            .containsExactly(Skills.LOAD_SKILL_TOOL);
                                    return c.replaceArguments(
                                            c.getRequest().getArguments().toBuilder()
                                                    .setToolNames(List.of())
                                                    .build());
                                },
                                c -> {
                                    assertThat(c.getRequest().getArguments().getToolNames())
                                            .isEmpty();
                                    return c.replaceArguments(
                                            c.getRequest().getArguments().toBuilder()
                                                    .setToolNames(selected)
                                                    .build());
                                }),
                        namedHooks(
                                c -> {
                                    assertThat(c.getRequest().getArguments().getToolNames())
                                            .isEqualTo(selected);
                                    assertThat(c.getRequest().getArguments().getMessages())
                                            .extracting(ChatMessage::getText)
                                            .containsExactly("question");
                                    steps.add("post");
                                    return c;
                                })));
        assertThat(invoke(ctx)).isEqualTo(Map.of("answer", 42));
        assertThat(steps).containsExactly("post");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsInvalidModelParamsEvenForCachedAnswers(boolean cached) {
        FakeChatModel model = new FakeChatModel();
        FakeRunnerContext ctx = new FakeRunnerContext(null).register("m", model);
        ctx.hooks.put(
                "m",
                new ChatHookChain(
                        namedHooks(
                                c -> {
                                    c.replaceArguments(
                                            c.getRequest().getArguments().toBuilder()
                                                    .setModelParam("extra", Double.NaN)
                                                    .build());
                                    return cached
                                            ? c.setResultMessage(ChatMessage.assistant("cached"))
                                            : c;
                                }),
                        List.of()));
        ChatModelInvoker.ChatAttemptFailed failure =
                assertThrows(ChatModelInvoker.ChatAttemptFailed.class, () -> invoke(ctx));
        assertThat(failure.error)
                .isInstanceOf(HookExecutionException.class)
                .hasMessageContaining("modelParams.extra must be finite JSON content");
        assertThat(failure.retryCount).isZero();
        assertThat(model.callCount).isZero();
    }

    @Test
    void unknownToolAddedByPreHookSkipsRetries() {
        FakeChatModel model = new FakeChatModel();
        FakeRunnerContext ctx = new FakeRunnerContext(null).register("m", model);
        ctx.hooks.put(
                "m",
                new ChatHookChain(
                        namedHooks(
                                c -> {
                                    steps.add("pre");
                                    return c.replaceArguments(
                                            c.getRequest().getArguments().toBuilder()
                                                    .setToolNames(List.of("missing"))
                                                    .build());
                                }),
                        List.of()));
        ChatModelInvoker.ChatAttemptFailed failure =
                assertThrows(ChatModelInvoker.ChatAttemptFailed.class, () -> invoke(ctx));
        assertThat(failure.error)
                .isInstanceOf(HookExecutionException.class)
                .hasMessageContaining("missing");
        assertThat(steps).containsExactly("pre");
        assertThat(model.callCount).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retriesRerunPreHooksAndOnlyPostProcessSuccess(boolean failOpeningTool) throws Exception {
        ResourceContext resources = mock(ResourceContext.class);
        Tool tool = mock(Tool.class);
        if (failOpeningTool) {
            when(resources.getResource("lookup", ResourceType.TOOL))
                    .thenThrow(new IllegalArgumentException("tool unavailable"))
                    .thenReturn(tool);
        } else {
            when(resources.getResource("lookup", ResourceType.TOOL)).thenReturn(tool);
        }
        FakeRunnerContext ctx = new FakeRunnerContext(null);
        ctx.chatToolResolver = new ChatToolResolver(resources, "lookup"::equals, null);
        ctx.register(
                "m",
                new FakeChatModel() {
                    @Override
                    public ChatResult chat(ChatRequest request) {
                        steps.add("provider");
                        callCount++;
                        if (!failOpeningTool && callCount == 1) {
                            throw new IllegalStateException("provider unavailable");
                        }
                        return ChatFixtures.response("{\"answer\":42}");
                    }
                });
        ctx.hooks.put(
                "m",
                new ChatHookChain(
                        namedHooks(
                                c -> {
                                    String model = steps.isEmpty() ? "fast" : "backup";
                                    steps.add("pre");
                                    return c.replaceArguments(
                                            c.getRequest().getArguments().toBuilder()
                                                    .setModelName(model)
                                                    .setToolNames(List.of("lookup"))
                                                    .build());
                                }),
                        namedHooks(
                                c -> {
                                    steps.add("post");
                                    return c;
                                })));
        assertThat(invoke(ctx)).isEqualTo(Map.of("answer", 42));
        assertThat(ctx.tracedModels).containsExactly("fast", "fast", "backup", "backup");
        assertThat(steps)
                .containsExactlyElementsOf(
                        failOpeningTool
                                ? List.of("pre", "pre", "provider", "post")
                                : List.of("pre", "provider", "pre", "provider", "post"));
    }

    @Test
    void cachedAnswerSkipsProviderAndConversionButStillRunsPostAndSchemaValidation()
            throws Exception {
        FakeChatModel setup =
                new FakeChatModel().withGateFailure(new IllegalStateException("must not probe"));
        FakeRunnerContext ctx = new FakeRunnerContext(null).register("m", setup);
        ctx.hooks.put(
                "m",
                new ChatHookChain(
                        namedHooks(c -> c.setResultMessage(ChatMessage.assistant("cached"))),
                        namedHooks(
                                c ->
                                        c.setResultMessage(
                                                ChatMessage.assistant("{\"answer\":42}")))));
        assertThat(invoke(ctx)).isEqualTo(Map.of("answer", 42));
        assertThat(setup.callCount).isZero();
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), id))
                .containsEntry("tokens_left", 100L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hookFailureSkipsRetriesAndChargesOnlyActualCalls(boolean reject) throws Exception {
        FakeChatModel setup =
                new FakeChatModel(
                        ChatFixtures.response(
                                "answer", Map.of("promptTokens", 3L, "completionTokens", 2L)));
        FakeRunnerContext ctx = replayingContext(null, false).register("m", setup);
        ctx.hooks.put(
                "m",
                new ChatHookChain(
                        namedHooks(
                                c -> {
                                    steps.add("pre");
                                    return reject ? c.rejectChatCall("denied") : c;
                                }),
                        namedHooks(
                                c -> {
                                    throw new IllegalStateException("redaction failed");
                                })));
        for (int i = 0; i < 2; i++) {
            ChatModelInvoker.ChatAttemptFailed failure =
                    assertThrows(ChatModelInvoker.ChatAttemptFailed.class, () -> invoke(ctx));
            assertThat(failure.retryCount).isZero();
            assertThat(failure.error)
                    .isInstanceOf(
                            reject ? CallRejectedException.class : HookExecutionException.class)
                    .hasMessageContaining(reject ? "denied" : "redaction failed");
            assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), id))
                    .containsEntry("tokens_left", reject ? 100L : 95L);
        }
        assertThat(steps).containsExactly("pre");
        assertThat(setup.callCount).isEqualTo(reject ? 0 : 1);
    }
}
