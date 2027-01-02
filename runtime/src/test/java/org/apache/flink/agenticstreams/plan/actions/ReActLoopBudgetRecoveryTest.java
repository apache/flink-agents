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

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.agents.ReActLoopBudget;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.TestingChatSetup;
import org.apache.flink.agenticstreams.api.chat.model.routing.Strategies;
import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.chat.ChatToolResolver;
import org.apache.flink.agenticstreams.plan.chat.HookedChatModelSetup;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain.NamedHook;
import org.apache.flink.agenticstreams.plan.routing.ModelRouter;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agenticstreams.runtime.actionstate.CallResult;
import org.apache.flink.agenticstreams.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agenticstreams.runtime.async.ContinuationContext;
import org.apache.flink.agenticstreams.runtime.context.JavaRunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.memory.IsolatedCachedMemoryStore;
import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Exercises action admission with real serialized durable results and memory update journals. */
class ReActLoopBudgetRecoveryTest {
    private final ChatRequestEvent request =
            new ChatRequestEvent("model", List.of(ChatMessage.user("hello")));
    private final BaseChatModelSetup model = mock(BaseChatModelSetup.class);
    private final List<Event> events = new ArrayList<>();
    private final List<Map<String, Object>> chargedStates = new ArrayList<>();
    private byte[] persisted;
    private ContinuationActionExecutor executor;

    @AfterEach
    void closeExecutor() {
        if (executor != null) {
            Thread.interrupted();
            executor.close();
        }
    }

    private static final class Crash extends Error {}

    private RunnerContextImpl context(
            ActionState journal, Map<String, Object> state, boolean crashAfterPersistence)
            throws Exception {
        AgentPlan plan = new AgentPlan(new Agent());
        plan.getConfig().set(AgentExecutionOptions.CHAT_ASYNC, false);
        plan.getConfig().set(AgentExecutionOptions.MODEL_MAX_RETRIES, 0);
        RunnerContextImpl ctx =
                spy(
                        new RunnerContextImpl(
                                null,
                                () -> {},
                                plan,
                                null,
                                "test",
                                TypeInformation.of(Event.class)
                                        .createSerializer(new SerializerConfigImpl()),
                                false));
        configureContext(ctx, journal, state, crashAfterPersistence);
        return ctx;
    }

    @SuppressWarnings("unchecked")
    private void configureContext(
            RunnerContextImpl ctx,
            ActionState journal,
            Map<String, Object> state,
            boolean crashAfterPersistence)
            throws Exception {
        MemoryObject memory =
                spy(
                        new MemoryObjectImpl(
                                MemoryObject.MemoryType.SENSORY,
                                new IsolatedCachedMemoryStore(),
                                "",
                                new ArrayList<>()));
        doReturn(memory).when(ctx).getSensoryMemory();
        doReturn(null).when(ctx).getActionMetricGroup();
        doReturn(model).when(ctx).getResource(anyString(), eq(ResourceType.CHAT_MODEL));
        doAnswer(
                        i -> {
                            events.add(i.getArgument(0));
                            return null;
                        })
                .when(ctx)
                .sendEvent(any());
        doAnswer(
                        i -> {
                            if (ReActLoopBudgetUtils.LOOP_BUDGET_CONTEXT.equals(i.getArgument(0))) {
                                Map<?, ?> contexts = i.getArgument(1);
                                if (contexts.containsKey(request.getId())) {
                                    chargedStates.add(
                                            new HashMap<>(
                                                    (Map<String, Object>)
                                                            contexts.get(request.getId())));
                                }
                            }
                            return i.callRealMethod();
                        })
                .when(memory)
                .set(anyString(), any());
        if (state != null) ReActLoopBudgetUtils.saveBudgetState(memory, request.getId(), state);
        ctx.setDurableExecutionContext(
                new RunnerContextImpl.DurableExecutionContext(
                        "key",
                        1L,
                        mock(Action.class),
                        new Event("chat"),
                        journal,
                        (key, seq, action, event, saved) -> {
                            persisted = ActionStateSerde.serialize(saved);
                            if (crashAfterPersistence) {
                                CallResult last =
                                        saved.getCallResult(saved.getCallResultCount() - 1);
                                if (!last.isPending()
                                        && !last.getFunctionId()
                                                .equals("react-loop:budget-admission")) {
                                    throw new Crash();
                                }
                            }
                        }));
    }

    private void run(RunnerContextImpl ctx) throws Exception {
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
    }

    private Map<String, Object> state(boolean expired, String mode) {
        Map<String, Object> result =
                new HashMap<>(
                        Map.of(
                                "turns_left",
                                2L,
                                "tokens_left",
                                20L,
                                "max_time_ms",
                                Long.MAX_VALUE,
                                "started_at_ms",
                                0L,
                                "mode",
                                mode));
        if (expired) result.put("max_time_ms", 1L);
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOFT", "HARD"})
    void admittedResultIsReplayedAfterDeadline(String mode) throws Exception {
        when(model.chat(any())).thenReturn(new ChatResult(ChatMessage.assistant("ordinary")));
        AtomicLong now = new AtomicLong(1500L);
        try (MockedStatic<ReActLoopBudgetUtils> mocked =
                mockStatic(ReActLoopBudgetUtils.class, CALLS_REAL_METHODS)) {
            mocked.when(ReActLoopBudgetUtils::currentTimeMillis).thenAnswer(inv -> now.get());
            Map<String, Object> initial = state(false, mode);
            initial.put("max_time_ms", 1000L);
            initial.put("started_at_ms", 1000L);
            RunnerContextImpl original = context(new ActionState(null), initial, true);
            assertThatThrownBy(() -> run(original)).isInstanceOf(Crash.class);
            now.set(2500L);
            ActionState journal = ActionStateSerde.deserialize(persisted);
            RunnerContextImpl restored = context(journal, initial, false);
            run(restored);
            verify(model, times(1)).chat(any());
            assertThat(ChatResponseEvent.fromEvent(events.get(0)).getResponse().getText())
                    .isEqualTo("ordinary");
            assertThat(journal.getCallResults())
                    .extracting(CallResult::getFunctionId)
                    .containsExactly("react-loop:budget-admission", "chat");
            // A new action has no recorded admission and must observe the elapsed deadline.
            assertThat(
                            ReActLoopBudgetUtils.tryStartTurn(
                                    context(new ActionState(null), initial, false),
                                    request.getId()))
                    .isEqualTo("TIME_BUDGET_EXCEEDED");
        }
    }

    @Test
    void closingResultIsReplayedWithItsAdmission() throws Exception {
        when(model.chat(argThat(r -> r != null && List.of().equals(r.getTools()))))
                .thenReturn(new ChatResult(ChatMessage.assistant("closing")));
        Map<String, Object> initial = state(true, "SOFT");
        assertThatThrownBy(() -> run(context(new ActionState(null), initial, true)))
                .isInstanceOf(Crash.class);
        ActionState journal = ActionStateSerde.deserialize(persisted);
        run(context(journal, initial, false));
        verify(model, times(1)).chat(argThat(r -> r != null && List.of().equals(r.getTools())));
        assertThat(ChatResponseEvent.fromEvent(events.get(0)).getResponse().getText())
                .isEqualTo("closing");
        assertThat(journal.getCallResults())
                .extracting(CallResult::getFunctionId)
                .containsExactly("react-loop:budget-admission", "chat:final");
    }

    @Test
    void reusedModelResultReconstructsUsageWithoutCallingProviderAgain() throws Exception {
        ChatResult answer =
                new ChatResult(
                        ChatMessage.assistant("done"),
                        null,
                        null,
                        new TokenUsage(3L, 2L),
                        null,
                        Map.of());
        when(model.chat(any())).thenReturn(answer);
        assertThatThrownBy(() -> run(context(new ActionState(null), state(false, "HARD"), true)))
                .isInstanceOf(Crash.class);
        chargedStates.clear();
        run(context(ActionStateSerde.deserialize(persisted), state(false, "HARD"), false));
        verify(model, times(1)).chat(any());
        assertThat(events).hasSize(1);
        assertThat(chargedStates.get(chargedStates.size() - 1))
                .containsEntry("turns_left", 1L)
                .containsEntry("tokens_left", 15L);
    }

    @Test
    void recoveryBeforeNativeConversionUsesTheSuccessfulRetry() throws Exception {
        List<String> calls = new ArrayList<>();
        request.withBudget(ReActLoopBudget.builder().maxTokens(20L).build());
        long uninterrupted = retryWithNativeConversion(new ActionState(request), calls, false);
        // The truncated call, successful retry and conversion use 2, 3 and 4 tokens.
        assertThat(uninterrupted).isEqualTo(11L);
        calls.clear();
        assertThatThrownBy(() -> retryWithNativeConversion(new ActionState(request), calls, true))
                .isInstanceOf(Crash.class);
        assertThat(calls).containsExactly("pre", "first", "pre", "retry");

        ActionState restored = ActionStateSerde.deserialize(persisted);
        assertThat(restored.getCallResults())
                .extracting(CallResult::getFunctionId)
                .containsExactly("chat:pre", "chat", "chat:pre", "chat");
        assertThat(retryWithNativeConversion(restored, calls, false)).isEqualTo(uninterrupted);
        assertThat(calls).containsExactly("pre", "first", "pre", "retry", "convert", "post");
    }

    private long retryWithNativeConversion(
            ActionState journal, List<String> calls, boolean interrupt) throws Exception {
        // Replay starts from action-entry memory. The journal restores call outcomes.
        ChatRequestEvent inputEvent = ChatRequestEvent.fromEvent(journal.getTaskEvent());
        RunnerContextImpl ctx = context(journal, null, false);
        ReActLoopBudgetUtils.initialize(ctx, inputEvent);
        if (interrupt) {
            ctx.setDurableExecutionContext(
                    new RunnerContextImpl.DurableExecutionContext(
                            "key",
                            1L,
                            mock(Action.class),
                            inputEvent,
                            journal,
                            (key, seq, action, event, saved) -> {
                                // Both attempts record a pre-hook call and a model call.
                                if (saved.getCallResultCount() == 4) {
                                    persisted = ActionStateSerde.serialize(saved);
                                    throw new Crash();
                                }
                            }));
        }
        NamedHook pre =
                new NamedHook(
                        "select",
                        c -> {
                            boolean first = calls.isEmpty();
                            calls.add("pre");
                            return c.replaceArguments(
                                    c.getRequest().getArguments().toBuilder()
                                            .setModelName(first ? "first" : "retry")
                                            .setModelParam("temperature", first ? 1 : 0)
                                            .build());
                        });
        NamedHook post =
                new NamedHook(
                        "audit",
                        c -> {
                            calls.add("post");
                            return c;
                        });
        BaseChatModelSetup setup =
                new TestingChatSetup(
                        new ResourceDescriptor(
                                "model", Map.of("connection", "c", "model", "default")),
                        null) {
                    @Override
                    public boolean willApplyNativeStructuredOutput(
                            Object schema, Map<String, Object> params) {
                        return true;
                    }

                    @Override
                    public ChatResult chat(ChatRequest input) {
                        Map<String, Object> params = input.getModelParams();
                        boolean conversion = input.getOutputSchema() != null;
                        boolean first = "first".equals(params.get("model"));
                        if (conversion) {
                            assertThat(params)
                                    .containsEntry("model", "retry")
                                    .containsEntry("temperature", 0);
                        }
                        String step = conversion ? "convert" : (String) params.get("model");
                        calls.add(step);
                        long completionTokens =
                                Map.of("first", 1L, "retry", 2L, "convert", 3L).get(step);
                        return new ChatResult(
                                ChatMessage.assistant(conversion ? "{\"answer\":42}" : "draft"),
                                null,
                                null,
                                new TokenUsage(1L, completionTokens),
                                first ? "length" : "stop",
                                Map.of());
                    }
                };
        HookedChatModelSetup hooked =
                new HookedChatModelSetup(
                        "model",
                        setup,
                        new ChatHookChain(List.of(pre), List.of(post)),
                        mock(ChatToolResolver.class));
        doReturn(hooked).when(ctx).getResource("model", ResourceType.CHAT_MODEL);
        ChatModelInvoker.ChatAttemptResult result =
                ChatModelInvoker.chatWithRetries(
                        inputEvent.getId(),
                        inputEvent.getModel(),
                        "chat",
                        inputEvent.getMessages(),
                        inputEvent.getPromptArgs(),
                        Map.class,
                        ctx,
                        1,
                        0L);
        assertThat(result.structuredOutput).isEqualTo(Map.of("answer", 42));
        assertThat(result.retryCount).isOne();
        return ((Number)
                        ReActLoopBudgetUtils.getBudgetState(
                                        ctx.getSensoryMemory(), inputEvent.getId())
                                .get("tokens_left"))
                .longValue();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void routedRecoveryRebuildsJudgeAndTargetUsageOnce(int crashAt) throws Exception {
        BaseChatModelSetup judge = mock(BaseChatModelSetup.class);
        when(judge.chat(any()))
                .thenReturn(
                        new ChatResult(
                                ChatMessage.assistant("target"),
                                null,
                                null,
                                new TokenUsage(10L, 5L),
                                null,
                                Map.of()));
        when(model.chat(any()))
                .thenReturn(
                        new ChatResult(
                                ChatMessage.assistant("done"),
                                null,
                                null,
                                new TokenUsage(1L, 1L),
                                null,
                                Map.of()));
        ModelRouter router =
                new ModelRouter(
                        org.apache.flink.agenticstreams.api.chat.model.routing.ModelRouter.of(
                                        "target")
                                .strategy(Strategies.llm("judge"))
                                .build(),
                        null);
        ChatRequestEvent request = new ChatRequestEvent("router", List.of(ChatMessage.user("hi")));
        ActionState journal = new ActionState(null);
        RunnerContextImpl original = context(journal, null, false);
        configureRouter(original, router, judge);
        ReActLoopBudgetUtils.saveBudgetState(
                original.getSensoryMemory(), request.getId(), state(false, "HARD"));
        AtomicInteger writes = new AtomicInteger();
        original.setDurableExecutionContext(
                new RunnerContextImpl.DurableExecutionContext(
                        "key",
                        1L,
                        mock(Action.class),
                        request,
                        journal,
                        (key, seq, action, event, saved) -> {
                            persisted = ActionStateSerde.serialize(saved);
                            if (writes.incrementAndGet() == crashAt) throw new Crash();
                        }));
        assertThatThrownBy(
                        () -> ChatModelAction.processChatRequestOrToolResponse(request, original))
                .isInstanceOf(Crash.class);
        assertThat(events.stream().filter(ChatResponseEvent.class::isInstance)).isEmpty();
        events.clear();
        ActionState recoveredJournal = ActionStateSerde.deserialize(persisted);
        RunnerContextImpl recovered = context(recoveredJournal, null, false);
        configureRouter(recovered, router, judge);
        ReActLoopBudgetUtils.saveBudgetState(
                recovered.getSensoryMemory(), request.getId(), state(false, "HARD"));
        List<Map<?, ?>> balances = new ArrayList<>();
        MemoryObject recoveredMemory = recovered.getSensoryMemory();
        doAnswer(
                        i -> {
                            if (ReActLoopBudgetUtils.LOOP_BUDGET_CONTEXT.equals(i.getArgument(0))) {
                                Map<?, ?> contexts = i.getArgument(1);
                                if (contexts.containsKey(request.getId()))
                                    balances.add(
                                            new HashMap<>(
                                                    (Map<?, ?>) contexts.get(request.getId())));
                            }
                            return i.callRealMethod();
                        })
                .when(recoveredMemory)
                .set(anyString(), any());
        ChatModelAction.processChatRequestOrToolResponse(request, recovered);
        verify(judge, times(1)).chat(any());
        verify(model, times(1)).chat(any());
        Map<?, ?> balance = balances.get(balances.size() - 1);
        assertThat(balance.get("turns_left")).isEqualTo(1L);
        assertThat(balance.get("tokens_left")).isEqualTo(3L);
        assertThat(recoveredJournal.getCallResults())
                .extracting(CallResult::getFunctionId)
                .containsExactly(
                        "react-loop:budget-admission",
                        "judge:router",
                        "route:router",
                        "chat:router:target");
        assertThat(events.stream().filter(ChatResponseEvent.class::isInstance)).hasSize(1);
        ChatResponseEvent response =
                (ChatResponseEvent)
                        events.stream()
                                .filter(ChatResponseEvent.class::isInstance)
                                .findFirst()
                                .orElseThrow();
        assertThat(response.getResponse().getText()).isEqualTo("done");
    }

    private void configureRouter(
            RunnerContextImpl ctx, ModelRouter router, BaseChatModelSetup judge) throws Exception {
        doReturn(true).when(ctx).hasResource("router", ResourceType.MODEL_ROUTER);
        doReturn(router).when(ctx).getResource("router", ResourceType.MODEL_ROUTER);
        doReturn(judge).when(ctx).getResource("judge", ResourceType.CHAT_MODEL);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void firstActionRestoresStartBeforeAdmission(int crashAfter) throws Exception {
        when(model.chat(any())).thenReturn(new ChatResult(ChatMessage.assistant("done")));
        ChatRequestEvent request =
                new ChatRequestEvent("model", List.of(ChatMessage.user("hi")))
                        .withBudget(
                                ReActLoopBudget.builder()
                                        .maxTime(Duration.ofMillis(300))
                                        .mode(ReActLoopBudget.BudgetMode.HARD)
                                        .build());
        RunnerContextImpl original = context(new ActionState(null), null, false);
        AtomicInteger writes = new AtomicInteger();
        original.setDurableExecutionContext(
                new RunnerContextImpl.DurableExecutionContext(
                        "key",
                        1L,
                        mock(Action.class),
                        request,
                        new ActionState(request),
                        (key, seq, action, event, saved) -> {
                            persisted = ActionStateSerde.serialize(saved);
                            if (writes.incrementAndGet() == crashAfter) throw new Crash();
                        }));
        AtomicLong now = new AtomicLong(1000L);
        try (MockedStatic<ReActLoopBudgetUtils> mocked =
                mockStatic(ReActLoopBudgetUtils.class, CALLS_REAL_METHODS)) {
            mocked.when(ReActLoopBudgetUtils::currentTimeMillis).thenAnswer(inv -> now.get());
            assertThatThrownBy(
                            () ->
                                    ChatModelAction.processChatRequestOrToolResponse(
                                            request, original))
                    .isInstanceOf(Crash.class);
            ActionState recoveredJournal = ActionStateSerde.deserialize(persisted);
            assertThat(recoveredJournal.getSensoryMemoryUpdates()).isEmpty();
            now.set(1350L);
            RunnerContextImpl recovered = context(recoveredJournal, null, false);
            ChatModelAction.processChatRequestOrToolResponse(request, recovered);
            assertThat(events).hasSize(1);
            assertThat(events.get(0)).isInstanceOf(ChatResponseEvent.class);
            ChatResponseEvent response = (ChatResponseEvent) events.get(0);
            if (crashAfter == 1) assertThat(response.getError()).contains("TIME_BUDGET_EXCEEDED");
            else assertThat(response.getResponse().getText()).isEqualTo("done");
            verify(model, times(crashAfter == 1 ? 0 : 1)).chat(any());
        }
    }

    @Test
    void initializationReplaysPersistedStartWithoutExtendingDeadline() throws Exception {
        ChatRequestEvent request =
                new ChatRequestEvent("model", List.of(ChatMessage.user("hi")))
                        .withBudget(
                                ReActLoopBudget.builder().maxTime(Duration.ofMinutes(1)).build());
        RunnerContextImpl original = context(new ActionState(null), null, true);
        assertThatThrownBy(() -> ReActLoopBudgetUtils.initialize(original, request))
                .isInstanceOf(Crash.class);
        ActionState journal = ActionStateSerde.deserialize(persisted);
        long start =
                Long.parseLong(
                        new String(
                                journal.getCallResult(0).getResultPayload(),
                                java.nio.charset.StandardCharsets.UTF_8));
        RunnerContextImpl restored = context(journal, null, false);
        ReActLoopBudgetUtils.initialize(restored, request);
        Map<String, Object> state =
                ReActLoopBudgetUtils.getBudgetState(restored.getSensoryMemory(), request.getId());
        assertThat(state.get("started_at_ms")).isEqualTo(start);
        assertThat(
                        ReActLoopBudgetUtils.tryStartTurn(
                                restored.getSensoryMemory(), request.getId(), start + 60_000))
                .isEqualTo("TIME_BUDGET_EXCEEDED");
        ReActLoopBudgetUtils.initialize(restored, request);
        assertThat(journal.getCallResultCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void initializationOnlyCreatesStartTimeWhenNoStateSurvived(boolean saved) throws Exception {
        Map<String, Object> previous = state(true, "HARD");
        RunnerContextImpl ctx = context(new ActionState(null), saved ? previous : null, false);
        ChatRequestEvent request =
                new ChatRequestEvent("model", List.of(ChatMessage.user("hi")))
                        .withBudget(
                                ReActLoopBudget.builder()
                                        .maxTurns(2)
                                        .maxTime(Duration.ofMinutes(1))
                                        .build());
        // Use the actual request identity for initialization.
        if (saved)
            ReActLoopBudgetUtils.saveBudgetState(ctx.getSensoryMemory(), request.getId(), previous);
        long before = System.currentTimeMillis();
        ReActLoopBudgetUtils.initialize(ctx, request);
        Map<String, Object> restored =
                ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId());
        if (saved) assertThat(restored).isEqualTo(previous);
        else
            assertThat(((Number) restored.get("started_at_ms")).longValue())
                    .isBetween(before, System.currentTimeMillis());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOFT", "HARD"})
    void admittedAsyncResultIsReplayedAfterDeadline(String mode) throws Exception {
        assumeTrue(Runtime.version().feature() >= 21, "async recovery needs JDK 21+");
        assertThat(ContinuationActionExecutor.isContinuationSupported()).isTrue();
        executor = new ContinuationActionExecutor(1);
        AtomicReference<Thread> providerThread = new AtomicReference<>();
        when(model.chat(any()))
                .thenAnswer(
                        inv -> {
                            providerThread.set(Thread.currentThread());
                            return new ChatResult(ChatMessage.assistant("ordinary"));
                        });
        Map<String, Object> initial =
                Map.of("max_time_ms", 1000L, "started_at_ms", 1000L, "mode", mode);
        AtomicLong now = new AtomicLong(1500L);
        try (MockedStatic<ReActLoopBudgetUtils> mocked =
                mockStatic(ReActLoopBudgetUtils.class, CALLS_REAL_METHODS)) {
            mocked.when(ReActLoopBudgetUtils::currentTimeMillis).thenAnswer(inv -> now.get());
            JavaRunnerContextImpl original = asyncContext(new ActionState(null), initial, true);
            assertThatThrownBy(() -> runAsync(original)).isInstanceOf(Crash.class);
            assertThat(providerThread.get()).isNotNull().isNotSameAs(Thread.currentThread());
            assertThat(events).isEmpty();

            now.set(2500L);
            ActionState journal = ActionStateSerde.deserialize(persisted);
            runAsync(asyncContext(journal, initial, false));
            verify(model, times(1)).chat(any());
            assertThat(events).hasSize(1);
            assertThat(ChatResponseEvent.fromEvent(events.get(0)).getResponse().getText())
                    .isEqualTo("ordinary");
            assertThat(journal.getCallResults())
                    .extracting(CallResult::getFunctionId)
                    .containsExactly("react-loop:budget-admission", "chat");
            assertThat(
                            ReActLoopBudgetUtils.tryStartTurn(
                                    asyncContext(new ActionState(null), initial, false),
                                    request.getId()))
                    .isEqualTo("TIME_BUDGET_EXCEEDED");
        }
    }

    private JavaRunnerContextImpl asyncContext(
            ActionState journal, Map<String, Object> state, boolean crashAfterPersistence)
            throws Exception {
        AgentPlan plan = new AgentPlan(new Agent());
        plan.getConfig().set(AgentExecutionOptions.CHAT_ASYNC, true);
        plan.getConfig().set(AgentExecutionOptions.MODEL_MAX_RETRIES, 0);
        JavaRunnerContextImpl ctx =
                spy(
                        new JavaRunnerContextImpl(
                                null,
                                () -> {},
                                plan,
                                null,
                                "test",
                                executor,
                                TypeInformation.of(Event.class)
                                        .createSerializer(new SerializerConfigImpl()),
                                false));
        ctx.setContinuationContext(new ContinuationContext());
        configureContext(ctx, journal, state, crashAfterPersistence);
        return ctx;
    }

    private void runAsync(JavaRunnerContextImpl ctx) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Runnable action =
                () -> {
                    try {
                        run(ctx);
                    } catch (Exception | Error error) {
                        failure.set(error);
                    }
                };
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!executor.executeAction(ctx.getContinuationContext(), action)) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.yield();
        }
        if (failure.get() instanceof Error) throw (Error) failure.get();
        if (failure.get() != null) throw (Exception) failure.get();
    }
}
