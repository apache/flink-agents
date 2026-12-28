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
package org.apache.flink.agents.plan.actions;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.agents.ReActLoopBudget;
import org.apache.flink.agents.api.agents.ReActLoopBudgetOptions;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.ReasoningBlock;
import org.apache.flink.agents.api.chat.messages.TokenUsage;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.trace.ExecutionReporter;
import org.apache.flink.agents.api.trace.LLMExecutionMetadataKeys;
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.ChatFixtures;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.metrics.Counter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.invocation.Invocation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Tests for {@link ChatModelAction#processChatRequestOrToolResponse} driven end to end: retry
 * behavior, execution reporting, the finish-reason gate, and tool-response handling.
 */
class ChatModelActionRetryTest {

    private static final ObjectMapper MAPPER = JacksonMapperFactory.builder().build();

    private static final Map<String, Object> LLM_METADATA =
            Map.of(LLMExecutionMetadataKeys.MODEL, "configured-model");

    @Mock private RunnerContext mockCtx;

    @Mock private BaseChatModelSetup mockChatModel;

    @Mock private FlinkAgentsMetricGroup mockActionMetricGroup;

    @Mock private FlinkAgentsMetricGroup mockModelMetricGroup;

    @Mock private Counter mockRetryCountCounter;

    @Mock private Counter mockRetryWaitMsCounter;

    private MemoryObject sensoryMemory;
    private List<Event> sentEvents;
    private List<String> durableCallIds;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        sentEvents = new ArrayList<>();
        durableCallIds = new ArrayList<>();
        sensoryMemory = createStatefulMemoryObject();

        // Wire up ChatModel
        when(mockChatModel.getConnectionName()).thenReturn("test-connection");

        // Wire up RunnerContext
        when(mockCtx.getResource(anyString(), eq(ResourceType.CHAT_MODEL)))
                .thenReturn(mockChatModel);
        when(mockCtx.getSensoryMemory()).thenReturn(sensoryMemory);
        when(mockCtx.getActionMetricGroup()).thenReturn(mockActionMetricGroup);
        doAnswer(inv -> sentEvents.add(inv.getArgument(0))).when(mockCtx).sendEvent(any());
        when(mockCtx.<ChatResult>durableExecute(any()))
                .thenAnswer(inv -> inv.<DurableCallable<ChatResult>>getArgument(0).call());

        // Wire up metric group chain
        when(mockActionMetricGroup.getSubGroup(anyString(), anyString()))
                .thenReturn(mockModelMetricGroup);
        when(mockModelMetricGroup.getCounter("retryCount")).thenReturn(mockRetryCountCounter);
        when(mockModelMetricGroup.getCounter("retryWaitMs")).thenReturn(mockRetryWaitMsCounter);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"TIME_BUDGET_EXCEEDED", "TOKEN_BUDGET_EXCEEDED", "TURN_BUDGET_EXCEEDED"})
    void exhaustedBudgetDoesNotConsumeTurn(String reason) throws Exception {
        UUID id = UUID.randomUUID();
        Map<String, Object> budgetState =
                new HashMap<>(
                        Map.of(
                                "turns_left",
                                reason.equals("TURN_BUDGET_EXCEEDED") ? 0L : 2L,
                                "tokens_left",
                                reason.equals("TOKEN_BUDGET_EXCEEDED") ? 0L : 10L,
                                "max_time_ms",
                                60L,
                                "started_at_ms",
                                0L,
                                "mode",
                                "HARD"));
        ReActLoopBudgetUtils.saveBudgetState(sensoryMemory, id, budgetState);
        Map<String, Object> original = new HashMap<>(budgetState);
        assertThat(
                        ReActLoopBudgetUtils.tryStartTurn(
                                sensoryMemory,
                                id,
                                reason.equals("TIME_BUDGET_EXCEEDED") ? 60L : 20L))
                .isEqualTo(reason);
        assertThat(budgetState).isEqualTo(original);
        assertThat(ReActLoopBudgetUtils.getBudgetState(sensoryMemory, id)).isEqualTo(original);
    }

    @Test
    void budgetUpdatesReadLatestStateAndPreserveEarlierMemoryValues() throws Exception {
        UUID id = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        ReActLoopBudgetUtils.saveBudgetState(
                sensoryMemory, id, Map.of("turns_left", 2L, "tokens_left", 20L, "mode", "HARD"));
        ReActLoopBudgetUtils.saveBudgetState(
                sensoryMemory, other, Map.of("turns_left", 4L, "tokens_left", 50L, "mode", "SOFT"));
        Map<?, ?> before =
                (Map<?, ?>) sensoryMemory.get(ReActLoopBudgetUtils.LOOP_BUDGET_CONTEXT).getValue();
        assertThat(ReActLoopBudgetUtils.tryStartTurn(sensoryMemory, id, 0L)).isNull();
        ReActLoopBudgetUtils.updateTokenBudgetState(
                sensoryMemory,
                id,
                ChatFixtures.response("judge", Map.of("promptTokens", 10, "completionTokens", 5)));
        Map<String, Object> afterJudge = ReActLoopBudgetUtils.getBudgetState(sensoryMemory, id);
        ReActLoopBudgetUtils.updateTokenBudgetState(
                sensoryMemory,
                id,
                ChatFixtures.response("target", Map.of("promptTokens", 1, "completionTokens", 1)));
        assertThat(ReActLoopBudgetUtils.getBudgetState(sensoryMemory, id))
                .containsEntry("turns_left", 1L)
                .containsEntry("tokens_left", 3L);
        ReActLoopBudgetUtils.updateTokenBudgetState(
                sensoryMemory,
                id,
                ChatFixtures.response("last", Map.of("promptTokens", 4, "completionTokens", 3)));
        assertThat(ReActLoopBudgetUtils.getBudgetState(sensoryMemory, id))
                .containsEntry("turns_left", 1L)
                .containsEntry("tokens_left", 0L);
        assertThat(ReActLoopBudgetUtils.tryStartTurn(sensoryMemory, id, 0L))
                .isEqualTo("TOKEN_BUDGET_EXCEEDED");
        assertThat(afterJudge).containsEntry("turns_left", 1L).containsEntry("tokens_left", 5L);
        assertThat(((Map<?, ?>) before.get(id)).get("turns_left")).isEqualTo(2L);
        assertThat(((Map<?, ?>) before.get(id)).get("tokens_left")).isEqualTo(20L);
        assertThat(ReActLoopBudgetUtils.getBudgetState(sensoryMemory, other))
                .containsEntry("tokens_left", 50L)
                .containsEntry("turns_left", 4L);
    }

    @Test
    void unlimitedTurnDoesNotCreateState() throws Exception {
        UUID id = UUID.randomUUID();
        assertThat(ReActLoopBudgetUtils.tryStartTurn(sensoryMemory, id, 0L)).isNull();
        ReActLoopBudgetUtils.updateTokenBudgetState(
                sensoryMemory,
                id,
                ChatFixtures.response(
                        "unlimited", Map.of("promptTokens", 10, "completionTokens", 5)));
        assertThat(ReActLoopBudgetUtils.getBudgetState(sensoryMemory, id)).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finalTurnToolCallsFailWithoutAnotherConversion(boolean nativeConversion) throws Exception {
        configureRetryStrategy(3, 0);
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")))
                        .withOutputSchema(Map.class);
        ReActLoopBudgetUtils.saveBudgetState(
                sensoryMemory, request.getId(), Map.of("turns_left", 0L, "mode", "SOFT"));
        ChatResult toolReply =
                new ChatResult(
                        ChatMessage.assistant(
                                List.of(new ToolCallBlock("unexpected", "lookup", Map.of()))));
        when(mockChatModel.willApplyNativeStructuredOutput(Map.class)).thenReturn(nativeConversion);
        when(mockChatModel.chat(any(), eq(List.of()), any(), any())).thenReturn(toolReply);
        ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);
        assertThat(sentEvents).hasSize(1);
        ChatResponseEvent response = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(response.isFailed()).isTrue();
        assertThat(response.getError()).contains("TURN_BUDGET_EXCEEDED");
        assertThat(response.getError()).contains("returned tool calls");
        verify(mockChatModel)
                .chat(any(), eq(List.of()), any(), nativeConversion ? eq(Map.class) : isNull());
        verify(mockChatModel, never()).chat(any(), any(), any());
        assertThat(ReActLoopBudgetUtils.getBudgetState(sensoryMemory, request.getId())).isNull();
    }

    @Test
    void restoredTimeKeepsStartAndIncludesRecovery() throws Exception {
        UUID id = UUID.randomUUID();
        Map<String, Object> budgetState =
                new HashMap<>(Map.of("max_time_ms", 60L, "started_at_ms", 0L, "mode", "HARD"));
        ReActLoopBudgetUtils.saveBudgetState(sensoryMemory, id, budgetState);
        assertThat(ReActLoopBudgetUtils.tryStartTurn(sensoryMemory, id, 20L)).isNull();
        Map<String, Object> restored =
                new HashMap<>(ReActLoopBudgetUtils.getBudgetState(sensoryMemory, id));
        assertThat(ReActLoopBudgetUtils.tryStartTurn(sensoryMemory, id, 60L))
                .isEqualTo("TIME_BUDGET_EXCEEDED");
        assertThat(ReActLoopBudgetUtils.tryStartTurn(sensoryMemory, id, 1000L))
                .isEqualTo("TIME_BUDGET_EXCEEDED");
        assertThat(restored).isEqualTo(budgetState);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void requestBudgetReplacesAllConfiguredDefaults(boolean override) throws Exception {
        var conf =
                new AgentConfiguration(
                        Map.of(
                                "react-loop.budget.max-turns", 1,
                                "react-loop.budget.max-time", "60 s",
                                "react-loop.budget.mode", "hard"));
        conf.set(AgentExecutionOptions.CHAT_ASYNC, false);
        when(mockCtx.getConfig()).thenReturn(conf);
        var request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")))
                        .withBudget(override ? ReActLoopBudget.builder().build() : null);
        when(mockChatModel.chat(any(), any(), any()))
                .thenReturn(
                        new ChatResult(
                                ChatMessage.assistant(
                                        List.of(new ToolCallBlock("a", "lookup", Map.of())))),
                        ChatFixtures.response("done"));
        ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);
        var batch = ToolRequestEvent.fromEvent(sentEvents.get(0));
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(batch, Map.of("a", ToolResponse.text("42"))), mockCtx);
        var end = ChatResponseEvent.fromEvent(sentEvents.get(1));
        if (override) assertThat(end.isSuccess()).isTrue();
        else assertThat(end.getError()).contains("TURN_BUDGET_EXCEEDED");
        verify(mockChatModel, times(override ? 2 : 1)).chat(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void timeLimitAllowsCurrentRoundRetriesAndConversion(boolean soft) throws Exception {
        configureRetryStrategy(1, 0);
        ((AgentConfiguration) mockCtx.getConfig())
                .set(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, Duration.ofMillis(100));
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")))
                        .withOutputSchema(Map.class);
        var now = new java.util.concurrent.atomic.AtomicLong(0);
        ReActLoopBudgetUtils.saveBudgetState(
                sensoryMemory,
                request.getId(),
                Map.of("max_time_ms", 60L, "started_at_ms", 0L, "mode", soft ? "SOFT" : "HARD"));
        when(mockChatModel.willApplyNativeStructuredOutput(Map.class)).thenReturn(true);
        when(mockChatModel.chat(any(), any(), any(), eq(Map.class)))
                .thenReturn(ChatFixtures.response("{\"answer\":\"42\"}"));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(mockChatModel.chat(any(), any(), any()))
                .thenAnswer(
                        inv -> {
                            now.set(1000);
                            if (calls.getAndIncrement() == 0) throw new RuntimeException("retry");
                            return ChatFixtures.response("done");
                        });
        try (var state =
                org.mockito.Mockito.mockStatic(
                        ReActLoopBudgetUtils.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            state.when(() -> ReActLoopBudgetUtils.tryStartTurn(any(), any()))
                    .thenAnswer(
                            inv ->
                                    ReActLoopBudgetUtils.tryStartTurn(
                                            ((RunnerContext) inv.getArgument(0)).getSensoryMemory(),
                                            inv.getArgument(1),
                                            now.get()));
            ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);
            assertThat(sentEvents).hasSize(1);
            assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isSuccess()).isTrue();
            assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getTotalRetryWaitMs())
                    .isEqualTo(100L);
            verify(mockChatModel, times(2)).chat(any(), any(), any());
            verify(mockChatModel).chat(any(), any(), any(), eq(Map.class));
        }
    }

    @Test
    void budgetDurationUsesWholeMilliseconds() {
        var budget = ReActLoopBudget.builder().maxTime(java.time.Duration.ofMillis(1)).build();
        assertThat(MAPPER.convertValue(budget, Map.class).get("max_time")).isEqualTo("PT0.001S");
        assertThat(
                        MAPPER.convertValue(
                                        MAPPER.convertValue(budget, Map.class),
                                        ReActLoopBudget.class)
                                .getMaxTime())
                .isEqualTo(java.time.Duration.ofMillis(1));
        var config = new AgentConfiguration();
        config.set(ReActLoopBudgetOptions.LOOP_MAX_TIME, java.time.Duration.ofMillis(1));
        assertThat(config.get(ReActLoopBudgetOptions.LOOP_MAX_TIME))
                .isEqualTo(java.time.Duration.ofMillis(1));
        for (Object value : List.of("1 ms", "PT0.001S", "1", 1)) {
            var parsedConfig =
                    new AgentConfiguration(
                            Map.of(ReActLoopBudgetOptions.LOOP_MAX_TIME.getKey(), value));
            assertThat(
                            ReActLoopBudget.builder()
                                    .maxTime(parsedConfig.get(ReActLoopBudgetOptions.LOOP_MAX_TIME))
                                    .build()
                                    .getMaxTime())
                    .isEqualTo(java.time.Duration.ofMillis(1));
        }
        for (long nanos : new long[] {0, -1000, 1000, 1_500_000}) {
            var duration = java.time.Duration.ofNanos(nanos);
            config.set(ReActLoopBudgetOptions.LOOP_MAX_TIME, duration);
            assertThat(config.get(ReActLoopBudgetOptions.LOOP_MAX_TIME)).isEqualTo(duration);
            when(mockCtx.getConfig()).thenReturn(config);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () ->
                                    ReActLoopBudgetUtils.initialize(
                                            mockCtx,
                                            new ChatRequestEvent(
                                                    "test-model", List.of(ChatMessage.user("hi")))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            mocks.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void tokenLimitAllowsCurrentRoundNativeSchemaConversion(boolean soft) throws Exception {
        configureRetryStrategy(3, 0);
        Map<String, Object> context = Map.of("task", "budgeted");
        when(mockChatModel.willApplyNativeStructuredOutput(Map.class)).thenReturn(true);
        when(mockChatModel.chat(any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response(
                                "the answer is 42",
                                Map.of("promptTokens", 3, "completionTokens", 2)));
        when(mockChatModel.chat(any(), any(), any(), eq(Map.class)))
                .thenReturn(ChatFixtures.response("{\"answer\":\"42\"}"));
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("compute")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Map.class)
                        .withUserContext(context)
                        .withBudget(
                                ReActLoopBudget.builder()
                                        .maxTokens(5L)
                                        .mode(
                                                soft
                                                        ? ReActLoopBudget.BudgetMode.SOFT
                                                        : ReActLoopBudget.BudgetMode.HARD)
                                        .build());
        ChatRequestEvent restored =
                ChatRequestEvent.fromEvent(Event.fromJson(MAPPER.writeValueAsString(request)));
        // Keep the Java class schema while exercising budget/context wire round-tripping.
        restored.setAttr("output_schema", Map.class);
        ChatModelAction.processChatRequestOrToolResponse(restored, mockCtx);
        assertThat(sentEvents).hasSize(1);
        ChatResponseEvent event = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(event.getUserContext()).isEqualTo(context);
        assertThat(event.isSuccess()).isTrue();
        assertThat(event.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        verify(mockChatModel).chat(any(), eq(List.of()), any(), eq(Map.class));
        verify(mockChatModel).chat(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void softClosingUsesNormalStructuredOutputValidation(boolean rowSchema) throws Exception {
        configureRetryStrategy(3, 0);
        Object schema =
                rowSchema
                        ? new OutputSchema(
                                new RowTypeInfo(
                                        new TypeInformation[] {BasicTypeInfo.STRING_TYPE_INFO},
                                        new String[] {"answer"}))
                        : Map.class;
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("finish")))
                        .withOutputSchema(schema);
        ReActLoopBudgetUtils.saveBudgetState(
                sensoryMemory, request.getId(), Map.of("turns_left", 0, "mode", "SOFT"));
        ChatResult response = ChatFixtures.response(rowSchema ? "{}" : "null");
        when(mockChatModel.chat(any(), eq(List.of()), any(), any())).thenReturn(response);

        ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);

        assertThat(sentEvents).hasSize(1);
        var completed = ChatResponseEvent.fromEvent(sentEvents.get(0));
        if (rowSchema) {
            assertThat(completed.isSuccess()).isFalse();
            assertThat(completed.getError())
                    .contains("missing field 'answer'", "TURN_BUDGET_EXCEEDED");
            verify(mockChatModel, times(4)).chat(any(), eq(List.of()), any(), any());
        } else {
            assertThat(completed.isSuccess()).isTrue();
            assertThat(completed.getStructuredOutput()).isNull();
            verify(mockChatModel).chat(any(), eq(List.of()), any(), any());
        }
        verify(mockChatModel, never()).chat(any(), any(), any());
    }

    @Test
    void softTurnLimitUsesStructuredClosingRound() throws Exception {
        configureRetryStrategy(3, 0);
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")))
                        .withOutputSchema(Map.class);
        ReActLoopBudgetUtils.saveBudgetState(
                sensoryMemory,
                request.getId(),
                Map.of("turns_left", 1, "tokens_left", 1L, "mode", "SOFT"));
        when(mockChatModel.willApplyNativeStructuredOutput(Map.class)).thenReturn(true);
        when(mockChatModel.chat(any(), any(), any()))
                .thenReturn(
                        new ChatResult(
                                ChatMessage.assistant(
                                        List.of(new ToolCallBlock("a", "lookup", Map.of())))));
        when(mockChatModel.chat(any(), eq(List.of()), any(), any()))
                .thenReturn(
                        ChatFixtures.response(
                                "the answer is 42",
                                Map.of("promptTokens", 3, "completionTokens", 2)));
        when(mockChatModel.chat(any(), any(), any(), eq(Map.class)))
                .thenReturn(
                        ChatFixtures.response("invalid"),
                        ChatFixtures.response("{\"answer\":\"42\"}"));
        ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);
        ToolRequestEvent batch = ToolRequestEvent.fromEvent(sentEvents.get(0));
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(batch, Map.of("a", ToolResponse.text("42"))), mockCtx);
        ChatResponseEvent end = ChatResponseEvent.fromEvent(sentEvents.get(1));
        assertThat(end.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        verify(mockChatModel).chat(any(), any(), any());
        verify(mockChatModel, times(2)).chat(any(), eq(List.of()), any(), any());
        verify(mockChatModel, times(2)).chat(any(), any(), any(), eq(Map.class));
        assertThat(end.getRetryCount()).isEqualTo(1);
    }

    @Test
    void hardTurnLimitAllowsLastToolBatchButStopsNextNormalTurn() throws Exception {
        configureRetryStrategy(3, 0);
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")));
        ReActLoopBudgetUtils.saveBudgetState(
                sensoryMemory, request.getId(), Map.of("turns_left", 1, "mode", "HARD"));
        ToolCallBlock first = new ToolCallBlock("a", "lookup", Map.of());
        ToolCallBlock second = new ToolCallBlock("b", "lookup", Map.of());
        when(mockChatModel.chat(any(), any(), any()))
                .thenReturn(new ChatResult(ChatMessage.assistant(List.of(first, second))));
        ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);
        ToolRequestEvent batch = ToolRequestEvent.fromEvent(sentEvents.get(0));
        assertThat(batch.getToolCalls()).containsExactly(first, second);
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(
                        batch, Map.of("a", ToolResponse.text("A"), "b", ToolResponse.text("B"))),
                mockCtx);
        assertThat(sentEvents).hasSize(2);
        ChatResponseEvent end = ChatResponseEvent.fromEvent(sentEvents.get(1));
        assertThat(end.getRequestId()).isEqualTo(request.getId());
        assertThat(end.getError()).contains("TURN_BUDGET_EXCEEDED");
        verify(mockChatModel).chat(any(), any(), any());
    }

    @Test
    void toolDispatchPreservesMessageMetadataWithoutInvocationMetadata() throws Exception {
        configureRetryStrategy(0, 0);
        ToolCallBlock call = new ToolCallBlock("provider-id", "f", Map.of("x", 1));
        ChatResult response =
                new ChatResult(
                        ChatMessage.assistant(
                                        List.of(
                                                new ReasoningBlock(
                                                        "private", Map.of("provider", "local")),
                                                call))
                                .withMetadata(Map.of("message_key", "value")),
                        "provider-model",
                        "response-id",
                        null,
                        "tool_calls",
                        Map.of("provider_only", "opaque"));
        when(mockChatModel.chat(any(), any(), any())).thenReturn(response);
        ChatMessage user = ChatMessage.user("hi");
        ChatRequestEvent request = new ChatRequestEvent("test-model", List.of(user));

        ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);

        Map<UUID, Map<String, Object>> context =
                (Map<UUID, Map<String, Object>>) sensoryMemory.get("_TOOL_CALL_CONTEXT").getValue();
        List<ChatMessage> history =
                (List<ChatMessage>) context.get(request.getId()).get("messages");
        assertThat(history).containsExactly(user, response.getMessage());
        ChatMessage assistant = history.get(1);
        assertThat(assistant.getMetadata())
                .containsExactlyEntriesOf(Map.of("message_key", "value"));
        assertThat(assistant.getToolCalls()).containsExactly(call);
        assertThat(sentEvents).hasSize(1);
        assertThat(ToolRequestEvent.fromEvent(sentEvents.get(0)).getToolCalls())
                .containsExactly(call);
    }

    @Test
    void chatSucceedsWithoutRetry_retryCountIsZero() throws Exception {
        configureRetryStrategy(3, 1);
        when(mockChatModel.chat(any(), any(), any())).thenReturn(ChatFixtures.response("hello"));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                mockCtx);

        assertThat(sentEvents).hasSize(1);
        ChatResponseEvent responseEvent = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(responseEvent.getRetryCount()).isEqualTo(0);
        assertThat(responseEvent.getTotalRetryWaitMs()).isEqualTo(0);

        // No retry metrics should be recorded
        verify(mockActionMetricGroup, never()).getSubGroup(anyString(), anyString());
    }

    @Test
    void chatRecordsTokenMetricsWithRequestScopedMetricGroup() throws Exception {
        configureRetryStrategy(0, 0);
        FlinkAgentsMetricGroup actionA = mock(FlinkAgentsMetricGroup.class);
        FlinkAgentsMetricGroup actionB = mock(FlinkAgentsMetricGroup.class);
        when(mockCtx.getActionMetricGroup()).thenReturn(actionA, actionB);

        ChatResult response =
                ChatFixtures.response(
                        "hello",
                        Map.of(
                                "model_name", "provider-model",
                                "promptTokens", 100L,
                                "completionTokens", 50L));
        when(mockChatModel.chat(any(), any(), any())).thenReturn(response);

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                mockCtx);

        verify(mockChatModel).recordTokenMetrics(actionA, "provider-model", 100L, 50L);
        verify(mockChatModel, never()).recordTokenMetrics(actionB, "provider-model", 100L, 50L);
    }

    @Test
    void chatReportsLlmExecution() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any())).thenReturn(ChatFixtures.response("hello"));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                reportingCtx);

        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter)
                .reportExecutionStarted(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        assertInvocationIdentities(reporter, 1);
    }

    @ParameterizedTest
    @MethodSource("providerMetadataCases")
    void reportsOnlySelectedProviderMetadata(
            Map<String, Object> fields, Map<String, Object> selected) throws Exception {
        RunnerContext ctx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(ctx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        new ChatResult(
                                ChatMessage.assistant("hello"),
                                "backend",
                                null,
                                null,
                                null,
                                fields));
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of()), ctx);
        Map<String, Object> expected = new HashMap<>(LLM_METADATA);
        if (!selected.isEmpty()) {
            expected.put("providerMetadata", selected);
        }
        verify((ExecutionReporter) ctx)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(expected));
    }

    private static Stream<Arguments> providerMetadataCases() {
        Map<String, Object> valid =
                Map.of("cached", false, "cost", 0, "latency", 2.5, "id", Long.MAX_VALUE);
        Map<Object, Object> mixed = new HashMap<>(valid);
        mixed.put(1, "bad key");
        mixed.put("", "empty key");
        mixed.put("nested", Map.of("hidden", true));
        mixed.put("invalid", List.of("one", 2));
        mixed.put("missing", null);
        mixed.put("nan", Double.NaN);
        mixed.put("infinite", Float.POSITIVE_INFINITY);
        return Stream.of(
                Arguments.of(Map.of("other", "private"), Map.of()),
                Arguments.of(Map.of("provider_metadata", "bad"), Map.of()),
                Arguments.of(Map.of("provider_metadata", Map.of()), Map.of()),
                Arguments.of(Map.of("provider_metadata", mixed, "other", "private"), valid));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportsProviderMetadataForEachToolRound(boolean includeFinalMetadata) throws Exception {
        RunnerContext ctx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(ctx);
        var failed = new ArrayList<>(List.of("primary"));
        var first =
                new ChatResult(
                        ChatMessage.assistant(List.of(new ToolCallBlock("a", "lookup", Map.of()))));
        first.getMetadata().put("provider_metadata", Map.of("member", "backup", "failed", failed));
        var last = ChatFixtures.response("done");
        Map<String, Object> expectedLast = new HashMap<>(LLM_METADATA);
        if (includeFinalMetadata) {
            last.getMetadata().put("provider_metadata", Map.of("member", "primary"));
            expectedLast.put("providerMetadata", Map.of("member", "primary"));
        }
        when(chatModel.chat(any(), any(), any())).thenReturn(first, last);

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi"))), ctx);
        failed.clear();
        var batch = ToolRequestEvent.fromEvent(sentEvents.get(0));
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(batch, Map.of("a", ToolResponse.text("42"))), ctx);

        ArgumentCaptor<Map<String, Object>> reports = ArgumentCaptor.forClass(Map.class);
        verify((ExecutionReporter) ctx, times(2))
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        reports.capture());
        assertThat(reports.getAllValues())
                .containsExactly(
                        Map.of(
                                "model",
                                "configured-model",
                                "providerMetadata",
                                Map.of("member", "backup", "failed", List.of("primary"))),
                        expectedLast);
    }

    @ParameterizedTest
    @MethodSource("responseUsageCases")
    void chatReportsUsageAndPreservesTokenMetricConditions(
            TokenUsage usage,
            String responseModel,
            Map<String, Object> expectedUsage,
            boolean metricsAvailable,
            boolean recordsMetrics)
            throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        if (!metricsAvailable) {
            when(reportingCtx.getActionMetricGroup()).thenReturn(null);
        }
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        new ChatResult(
                                ChatMessage.assistant("hello"),
                                responseModel,
                                null,
                                usage,
                                null,
                                Map.of()));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of()), reportingCtx);

        Map<String, Object> expectedMetadata = new HashMap<>(LLM_METADATA);
        if (!expectedUsage.isEmpty()) {
            expectedMetadata.put("usage", expectedUsage);
        }
        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter)
                .reportExecutionStarted(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(expectedMetadata));
        if (recordsMetrics) {
            verify(chatModel)
                    .recordTokenMetrics(
                            mockActionMetricGroup,
                            responseModel,
                            usage.getPromptTokens(),
                            usage.getCompletionTokens());
        } else {
            verify(chatModel, never()).recordTokenMetrics(any(), anyString(), anyLong(), anyLong());
        }
        assertInvocationIdentities(reporter, 1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isFalse();
    }

    private static Stream<Arguments> responseUsageCases() {
        return Stream.of(
                Arguments.of(
                        new TokenUsage(100L, 50L),
                        "metric-model",
                        Map.of("promptTokens", 100L, "completionTokens", 50L),
                        true,
                        true),
                Arguments.of(
                        new TokenUsage(100L, 50L),
                        "metric-model",
                        Map.of("promptTokens", 100L, "completionTokens", 50L),
                        false,
                        false),
                Arguments.of(
                        new TokenUsage(null, 50L),
                        "metric-model",
                        Map.of("completionTokens", 50L),
                        true,
                        false),
                Arguments.of(
                        new TokenUsage(0L, 50L),
                        "metric-model",
                        Map.of("promptTokens", 0L, "completionTokens", 50L),
                        true,
                        true),
                Arguments.of(
                        new TokenUsage(100L, 50L),
                        "",
                        Map.of("promptTokens", 100L, "completionTokens", 50L),
                        true,
                        true),
                Arguments.of(
                        new TokenUsage(5L, 0L),
                        null,
                        Map.of("promptTokens", 5L, "completionTokens", 0L),
                        true,
                        false),
                Arguments.of(
                        new TokenUsage(5L, 0L),
                        "metric-model",
                        Map.of("promptTokens", 5L, "completionTokens", 0L),
                        true,
                        true),
                Arguments.of(
                        new TokenUsage(null, 0L),
                        "metric-model",
                        Map.of("completionTokens", 0L),
                        true,
                        false),
                Arguments.of(
                        new TokenUsage(5L, null),
                        "metric-model",
                        Map.of("promptTokens", 5L),
                        true,
                        false),
                Arguments.of(new TokenUsage(null, null), "metric-model", Map.of(), true, false),
                Arguments.of(null, "metric-model", Map.of(), true, false));
    }

    @Test
    void chatReportsStructuredOutputParserExecution() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("{\"answer\":\"42\"}"));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter)
                .reportExecutionStarted(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.PARSER),
                        eq(Agent.STRUCTURED_OUTPUT),
                        eq(Map.of()));
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.PARSER),
                        eq(Agent.STRUCTURED_OUTPUT),
                        eq(Map.of()));
        assertInvocationIdentities(reporter, 2);
    }

    @Test
    void chatRetriesStructuredOutputParseErrorWithoutFailingLlm() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(reportingCtx.getConfig()).thenReturn(readableConfig(1, 0));
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response("not-json", Map.of("promptTokens", 11L)),
                        ChatFixtures.response(
                                "{\"answer\":\"42\"}", Map.of("completionTokens", 0L)));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        verify(chatModel, times(2)).chat(any(), any(), any());

        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter, times(2))
                .reportExecutionStarted(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(
                                Map.of(
                                        "model",
                                        "configured-model",
                                        "usage",
                                        Map.of("promptTokens", 11L))));
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(
                                Map.of(
                                        "model",
                                        "configured-model",
                                        "usage",
                                        Map.of("completionTokens", 0L))));
        verify(reporter)
                .reportExecutionFailed(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.PARSER),
                        eq(Agent.STRUCTURED_OUTPUT),
                        eq(Map.of()),
                        any(Exception.class),
                        eq(ExecutionReporter.ProblemCategories.MODEL_OUTPUT_PARSE_ERROR));
        verify(reporter, never())
                .reportExecutionFailed(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA),
                        any(Throwable.class),
                        any());
        assertInvocationIdentities(reporter, 4);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void chatReportsEachRetriedModelInvocation(boolean async) throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(reportingCtx.getConfig()).thenReturn(readableConfig(1, 0, async));
        when(chatModel.chat(any(), any(), any()))
                .thenThrow(new RuntimeException("transient error"))
                .thenReturn(
                        new ChatResult(
                                ChatMessage.assistant("success"),
                                null,
                                null,
                                new TokenUsage(null, 0L),
                                null,
                                Map.of("provider_metadata", Map.of("cached", false))));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                reportingCtx);

        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter, times(2))
                .reportExecutionStarted(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        verify(reporter)
                .reportExecutionFailed(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA),
                        any(ChatModelInvoker.InvocationFailure.class),
                        eq(ExecutionReporter.ProblemCategories.MODEL_CALL_FAILED));
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(
                                Map.of(
                                        "model",
                                        "configured-model",
                                        "providerMetadata",
                                        Map.of("cached", false),
                                        "usage",
                                        Map.of("completionTokens", 0L))));
        assertInvocationIdentities(reporter, 2);
    }

    @Test
    void chatRetriesWithExponentialBackoff() throws Exception {
        // 1 second base interval; fail once then succeed -> wait 1s (1 * 2^0)
        configureRetryStrategy(3, 1);

        AtomicInteger callCount = new AtomicInteger(0);
        when(mockChatModel.chat(any(), any(), any()))
                .thenAnswer(
                        inv -> {
                            int count = callCount.incrementAndGet();
                            if (count <= 1) {
                                throw new RuntimeException("transient error");
                            }
                            return ChatFixtures.response("success");
                        });

        long startTime = System.currentTimeMillis();
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                mockCtx);
        long elapsed = System.currentTimeMillis() - startTime;

        assertThat(sentEvents).hasSize(1);
        ChatResponseEvent responseEvent = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(responseEvent.getRetryCount()).isEqualTo(1);
        // 1s interval, one retry: 1000 ms, not a truncated second count.
        assertThat(responseEvent.getTotalRetryWaitMs()).isEqualTo(1000L);
        assertThat(elapsed).isGreaterThanOrEqualTo(1000L);

        // Retry health belongs to the ChatModel resource, not the provider connection or model.
        verify(mockActionMetricGroup).getSubGroup("model_resource", "test-model");
        verify(mockRetryCountCounter).inc(1);
        verify(mockRetryWaitMsCounter).inc(1000L);
    }

    @Test
    void chatRetryOfOneHundredMillisRecordsOneHundred() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.MODEL_MAX_RETRIES, 1);
        config.set(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, Duration.ofMillis(100));
        config.set(AgentExecutionOptions.CHAT_ASYNC, false);
        when(mockCtx.getConfig()).thenReturn(config);

        AtomicInteger callCount = new AtomicInteger(0);
        when(mockChatModel.chat(any(), any(), any()))
                .thenAnswer(
                        inv -> {
                            if (callCount.incrementAndGet() == 1) {
                                throw new RuntimeException("transient error");
                            }
                            return ChatFixtures.response("success");
                        });

        long startTime = System.currentTimeMillis();
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                mockCtx);
        long elapsed = System.currentTimeMillis() - startTime;

        ChatResponseEvent responseEvent = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(responseEvent.getRetryCount()).isEqualTo(1);
        assertThat(responseEvent.getTotalRetryWaitMs()).isEqualTo(100L);
        assertThat(elapsed).isGreaterThanOrEqualTo(100L);
        verify(mockRetryCountCounter).inc(1);
        verify(mockRetryWaitMsCounter).inc(100L);
    }

    @Test
    void chatExhaustsRetriesAndReturnsFailure() throws Exception {
        configureRetryStrategy(2, 0);

        when(mockChatModel.chat(any(), any(), any()))
                .thenThrow(new RuntimeException("persistent error"));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                mockCtx);
        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getError())
                .contains("persistent error");

        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
        verify(mockActionMetricGroup).getSubGroup("model_resource", "test-model");
        verify(mockRetryCountCounter).inc(2);
        verify(mockRetryWaitMsCounter).inc(0);
    }

    @Test
    void chatResponseEventDefaultConstructorHasZeroRetryInfo() {
        UUID requestId = UUID.randomUUID();
        ChatResult msg = ChatFixtures.response("test");
        ChatResponseEvent event = ChatResponseEvent.success(requestId, msg);

        assertThat(event.getRetryCount()).isEqualTo(0);
        assertThat(event.getTotalRetryWaitMs()).isEqualTo(0);
        assertThat(event.getRequestId()).isEqualTo(requestId);
    }

    @Test
    void chatResponseEventFullConstructorCarriesRetryInfo() {
        UUID requestId = UUID.randomUUID();
        ChatResult msg = ChatFixtures.response("test");
        ChatResponseEvent event =
                ChatResponseEvent.success(requestId, msg)
                        .withRetryCount(5)
                        .withTotalRetryWaitMs(31);

        assertThat(event.getRetryCount()).isEqualTo(5);
        assertThat(event.getTotalRetryWaitMs()).isEqualTo(31);
    }

    @Test
    void retryWaitIntervalDefaultValue() {
        assertThat(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL.getDefaultValue())
                .isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void processToolResponseForwardsSavedArgumentsToChat() throws Exception {
        configureRetryStrategy(0, 0);

        UUID initialRequestId = UUID.randomUUID();
        UUID toolRequestEventId = UUID.randomUUID();
        String toolCallId = "call-1";
        Map<String, Object> savedPromptArgs = Map.of("k", "v");

        sensoryMemory.set(
                "_TOOL_CALL_CONTEXT",
                Map.of(
                        initialRequestId,
                        Map.of(
                                "tool_request_id",
                                toolRequestEventId,
                                "model",
                                "test-model",
                                "prompt_args",
                                savedPromptArgs,
                                "messages",
                                List.of(ChatMessage.user("hi")))));

        when(mockChatModel.chat(any(), any(), any())).thenReturn(ChatFixtures.response("done"));

        ToolResponseEvent toolResponseEvent =
                new ToolResponseEvent(
                                toolRequestEventId,
                                Map.of(toolCallId, ToolResponse.text("42")),
                                Map.of(toolCallId, true),
                                Map.of())
                        .withChatRequestId(initialRequestId);

        ChatModelAction.processChatRequestOrToolResponse(toolResponseEvent, mockCtx);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> promptArgsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(mockChatModel).chat(any(), promptArgsCaptor.capture(), any());
        assertThat(promptArgsCaptor.getValue()).isEqualTo(savedPromptArgs);
    }

    @Test
    void chatRejectsTruncatedTextResponse() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response("partial answ", Map.of("finish_reason", "length")));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                reportingCtx);
        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getError()).contains("truncated");
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getError()).contains("token");

        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
    }

    @Test
    void chatRejectsContentFilteredTextResponse() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("", Map.of("finish_reason", "content_filter")));

        // Both rejection messages interpolate the finish reason, so the literal
        // content_filter appears in either one and cannot tell them apart. These
        // match prose unique to the filtering message.
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                reportingCtx);
        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getError()).contains("withheld");
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getError())
                .contains("content filter");

        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
    }

    @Test
    void chatRejectsTruncatedToolCallResponseBeforeDispatchingTools() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response(
                                "",
                                List.of(
                                        Map.of(
                                                "id",
                                                "call-1",
                                                "function",
                                                Map.of("name", "f", "arguments", Map.of()))),
                                Map.of("finish_reason", "length")));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                reportingCtx);
        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getError()).contains("truncated");

        // A truncated tool call carries arguments the model never finished writing,
        // so no ToolRequestEvent may leave the action.
        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"length", "content_filter"})
    void chatRejectedFinishReasonSkipsStructuredOutput(String finishReason) throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response(
                                "{\"answer\":\"42\"}",
                                Map.of(
                                        "finish_reason",
                                        finishReason,
                                        "model_name",
                                        "provider-model",
                                        "promptTokens",
                                        100L,
                                        "completionTokens",
                                        50L)));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);
        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();

        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        // The model call itself succeeded and spent its full token budget, so both
        // must be recorded before the response is rejected.
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(
                                Map.of(
                                        "model",
                                        "configured-model",
                                        "usage",
                                        Map.of("promptTokens", 100L, "completionTokens", 50L))));
        verify(chatModel).recordTokenMetrics(mockActionMetricGroup, "provider-model", 100L, 50L);
        // The parse is never attempted, so nothing about it is reported. The failed
        // check is unscoped: the rejection must not be reported as a failure of any
        // entity, the model call included.
        verify(reporter, never())
                .reportExecutionStarted(
                        anyString(), eq(ExecutionReporter.EntityTypes.PARSER), anyString(), any());
        verify(reporter, never())
                .reportExecutionSucceeded(
                        anyString(), eq(ExecutionReporter.EntityTypes.PARSER), anyString(), any());
        verify(reporter, never())
                .reportExecutionFailed(anyString(), anyString(), anyString(), any(), any(), any());
        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
    }

    @Test
    void chatWithoutRetriesReturnsFailedResponse() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(reportingCtx.getConfig()).thenReturn(readableConfig());
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response("partial answ", Map.of("finish_reason", "length")));

        // A zero retry budget produces a failed event without forwarding the truncated content.
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                reportingCtx);

        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isTrue();
    }

    private static Stream<Map<String, Object>> acceptedFinishReasons() {
        return Stream.of(
                Map.of("finish_reason", "stop"),
                Map.of("finish_reason", "tool_calls"),
                Map.of("finish_reason", "some_vendor_reason"),
                Map.of());
    }

    @ParameterizedTest
    @MethodSource("acceptedFinishReasons")
    void chatAcceptedFinishReasonReachesTheResponseEvent(Map<String, Object> extraArgs)
            throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("hello", extraArgs));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                reportingCtx);

        assertThat(sentEvents).hasSize(1);
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getResponse().getText())
                .isEqualTo("hello");
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).getResponse().getFinishReason())
                .isEqualTo(extraArgs.get("finish_reason"));
    }

    /**
     * The conversion instruction that leads the schema-carrying call's message, spelled out rather
     * than read from the invoker so the assertion pins the exact words a provider receives.
     */
    private static final String FINALIZE_DIRECTIVE =
            "Convert the response below into the required structured output format."
                    + " Preserve its meaning and do not add or infer any new information.\n\n"
                    + "Response:\n";

    private static OutputSchema rowTypeSchema() {
        return new OutputSchema(
                new RowTypeInfo(
                        new TypeInformation[] {BasicTypeInfo.STRING_TYPE_INFO},
                        new String[] {"answer"}));
    }

    @Test
    @SuppressWarnings("unchecked")
    void nativeSchemaConvertsTheFinalAnswerInASeparateSchemaCarryingCall() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        ChatResult loopAnswer = ChatFixtures.response("the answer is 42");
        when(chatModel.chat(any(), any(), any())).thenReturn(loopAnswer);
        when(chatModel.willApplyNativeStructuredOutput(Map.class)).thenReturn(true);
        when(chatModel.chat(any(), any(), any(), any()))
                .thenReturn(ChatFixtures.response("{\"answer\":\"42\"}"));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        ArgumentCaptor<List<ChatMessage>> messages = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<Tool>> tools = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(chatModel)
                .chat(messages.capture(), tools.capture(), params.capture(), eq(Map.class));
        // Only the directive and the answer's text: no part of the loop's request is resent.
        List<ChatMessage> sent = messages.getValue();
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).getRole()).isEqualTo(MessageRole.USER);
        assertThat(sent.get(0).getText()).isEqualTo(FINALIZE_DIRECTIVE + "the answer is 42");
        assertThat(tools.getValue()).isEmpty();
        assertThat(params.getValue()).isEmpty();
        verify(chatModel, times(1)).chat(any(), any(), any());
        assertThat(durableCallIds).containsExactly("chat", "chat:final");

        // The loop's prose cannot be parsed, so a structured output proves the conversion's
        // response is the one parsed and returned.
        ChatResponseEvent event = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(event.isFailed()).isFalse();
        assertThat(event.getResponse().getText()).isEqualTo("{\"answer\":\"42\"}");
        assertThat(event.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));

        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter, times(2))
                .reportExecutionStarted(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        verify(reporter, times(2))
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        assertInvocationIdentities((ExecutionReporter) reportingCtx, 3);
    }

    @Test
    void schemaKeptInThePromptIssuesNoFinalizationCall() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("{\"answer\":\"42\"}"));
        when(chatModel.willApplyNativeStructuredOutput(any())).thenReturn(false);
        OutputSchema schema = rowTypeSchema();

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(schema),
                reportingCtx);

        // Consulted and answered no: without this the test cannot tell a suppressed
        // finalization from an invoker that never asks.
        verify(chatModel).willApplyNativeStructuredOutput(schema);
        verify(chatModel, never()).chat(any(), any(), any(), any());
        assertThat(durableCallIds).containsExactly("chat");
        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter, times(1))
                .reportExecutionStarted(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        verify(reporter, times(1))
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isFalse();
        assertInvocationIdentities((ExecutionReporter) reportingCtx, 2);
    }

    @Test
    void requestWithoutSchemaDoesNotConsultTheGate() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any())).thenReturn(ChatFixtures.response("hello"));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "test-model", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                reportingCtx);

        verify(chatModel, never()).willApplyNativeStructuredOutput(any());
        verify(chatModel, never()).chat(any(), any(), any(), any());
    }

    @Test
    void toolCallResponseIssuesNoFinalizationCall() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response(
                                "",
                                List.of(
                                        Map.of(
                                                "id",
                                                "call-1",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of("name", "lookup", "arguments", Map.of())))));
        when(chatModel.willApplyNativeStructuredOutput(any())).thenReturn(true);

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        verify(chatModel).willApplyNativeStructuredOutput(Map.class);
        verify(chatModel, never()).chat(any(), any(), any(), any());
        assertThat(durableCallIds).containsExactly("chat");
        assertThat(sentEvents).hasSize(1);
        assertThat(sentEvents.get(0).getType()).isEqualTo(ToolRequestEvent.EVENT_TYPE);
    }

    @Test
    void finalizationCallFailureIsAModelCallFailureThatConsumesTheRetryBudget() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(reportingCtx.getConfig()).thenReturn(readableConfig(1, 0));
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("the answer is 42"));
        when(chatModel.willApplyNativeStructuredOutput(any())).thenReturn(true);
        when(chatModel.chat(any(), any(), any(), any()))
                .thenThrow(new RuntimeException("conversion call exploded"));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        // The retry repeats the whole attempt, loop call included.
        verify(chatModel, times(2)).chat(any(), any(), any());
        verify(chatModel, times(2)).chat(any(), any(), any(), any());
        ChatResponseEvent event = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(event.isFailed()).isTrue();
        assertThat(event.getRetryCount()).isEqualTo(1);
        assertThat(event.getError())
                .isEqualTo("java.lang.RuntimeException: conversion call exploded");

        // Per attempt: the loop call starts and succeeds, the conversion starts and fails.
        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter, times(4))
                .reportExecutionStarted(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        verify(reporter, times(2))
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA));
        verify(reporter, times(2))
                .reportExecutionFailed(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(LLM_METADATA),
                        any(ChatModelInvoker.InvocationFailure.class),
                        eq(ExecutionReporter.ProblemCategories.MODEL_CALL_FAILED));
        assertInvocationIdentities((ExecutionReporter) reportingCtx, 4);
    }

    @Test
    void unparseableConversionConsumesTheRetryBudget() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(reportingCtx.getConfig()).thenReturn(readableConfig(1, 0));
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("the answer is 42"));
        when(chatModel.willApplyNativeStructuredOutput(any())).thenReturn(true);
        when(chatModel.chat(any(), any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response("not-json"),
                        ChatFixtures.response("{\"answer\":\"42\"}"));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        verify(chatModel, times(2)).chat(any(), any(), any());
        verify(chatModel, times(2)).chat(any(), any(), any(), any());
        assertThat(durableCallIds).containsExactly("chat", "chat:final", "chat", "chat:final");
        ChatResponseEvent event = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(event.isFailed()).isFalse();
        assertThat(event.getRetryCount()).isEqualTo(1);
        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter)
                .reportExecutionFailed(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.PARSER),
                        eq(Agent.STRUCTURED_OUTPUT),
                        eq(Map.of()),
                        any(Exception.class),
                        eq(ExecutionReporter.ProblemCategories.MODEL_OUTPUT_PARSE_ERROR));
        assertInvocationIdentities((ExecutionReporter) reportingCtx, 6);
    }

    @Test
    void gateIsEvaluatedOncePerInvocationAcrossRetries() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(reportingCtx.getConfig()).thenReturn(readableConfig(2, 0));
        when(chatModel.chat(any(), any(), any()))
                .thenThrow(new RuntimeException("transient error"))
                .thenThrow(new RuntimeException("transient error"))
                .thenReturn(ChatFixtures.response("{\"answer\":\"42\"}"));
        when(chatModel.willApplyNativeStructuredOutput(any())).thenReturn(false);

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        verify(chatModel, times(3)).chat(any(), any(), any());
        verify(chatModel, times(1)).willApplyNativeStructuredOutput(any());
        assertThat(ChatResponseEvent.fromEvent(sentEvents.get(0)).isFailed()).isFalse();
    }

    @Test
    void gateFailureFailsTheRequestWithoutAModelCall() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(reportingCtx.getConfig()).thenReturn(readableConfig(2, 0));
        when(chatModel.willApplyNativeStructuredOutput(any()))
                .thenThrow(new IllegalArgumentException("NATIVE cannot apply this schema"));

        // The action completes the request with a failed response instead of throwing.
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        verify(chatModel, never()).chat(any(), any(), any());
        verify(chatModel, never()).chat(any(), any(), any(), any());
        verify(reportingCtx, never()).durableExecute(any());
        assertThat(sentEvents).hasSize(1);
        ChatResponseEvent event = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(event.isFailed()).isTrue();
        assertThat(event.getRetryCount()).isZero();
        assertThat(event.getError())
                .isEqualTo("java.lang.IllegalArgumentException: NATIVE cannot apply this schema");
        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter, never())
                .reportExecutionStarted(
                        anyString(), eq(ExecutionReporter.EntityTypes.LLM), anyString(), any());
    }

    @Test
    void finalizationResponseTokensAreRecorded() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response(
                                "the answer is 42",
                                Map.of(
                                        "model_name", "provider-model",
                                        "promptTokens", 10L,
                                        "completionTokens", 5L)));
        when(chatModel.willApplyNativeStructuredOutput(any())).thenReturn(true);
        when(chatModel.chat(any(), any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response(
                                "{\"answer\":\"42\"}",
                                Map.of(
                                        "model_name", "provider-model",
                                        "promptTokens", 100L,
                                        "completionTokens", 50L)));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        verify(chatModel).recordTokenMetrics(mockActionMetricGroup, "provider-model", 10L, 5L);
        verify(chatModel).recordTokenMetrics(mockActionMetricGroup, "provider-model", 100L, 50L);
        assertInvocationIdentities((ExecutionReporter) reportingCtx, 3);
        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(
                                Map.of(
                                        "model",
                                        "configured-model",
                                        "usage",
                                        Map.of("promptTokens", 10L, "completionTokens", 5L))));
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(
                                Map.of(
                                        "model",
                                        "configured-model",
                                        "usage",
                                        Map.of("promptTokens", 100L, "completionTokens", 50L))));
    }

    @Test
    void truncatedConversionIsRejectedBeforeParsing() throws Exception {
        RunnerContext reportingCtx = reportingRunnerContext();
        BaseChatModelSetup chatModel = configureReportingChatContext(reportingCtx);
        when(chatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("the answer is 42"));
        when(chatModel.willApplyNativeStructuredOutput(any())).thenReturn(true);
        when(chatModel.chat(any(), any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response(
                                "{\"answer\":\"4",
                                Map.of(
                                        "finish_reason",
                                        "length",
                                        "promptTokens",
                                        9L,
                                        "completionTokens",
                                        0L,
                                        "model_name",
                                        "provider-model")));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(Map.class),
                reportingCtx);

        ChatResponseEvent event = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(event.isFailed()).isTrue();
        assertThat(event.getError()).contains("truncated");
        ExecutionReporter reporter = (ExecutionReporter) reportingCtx;
        verify(reporter, never())
                .reportExecutionStarted(
                        anyString(), eq(ExecutionReporter.EntityTypes.PARSER), anyString(), any());
        assertInvocationIdentities((ExecutionReporter) reportingCtx, 2);
        verify(chatModel).recordTokenMetrics(mockActionMetricGroup, "provider-model", 9L, 0L);
        verify(reporter)
                .reportExecutionSucceeded(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.LLM),
                        eq("test-model"),
                        eq(
                                Map.of(
                                        "model",
                                        "configured-model",
                                        "usage",
                                        Map.of("promptTokens", 9L, "completionTokens", 0L))));
    }

    @Test
    void omittedContextStaysOffTheResponse() throws Exception {
        configureRetryStrategy(0, 0);
        when(mockChatModel.chat(any(), any(), any())).thenReturn(ChatFixtures.response("hello"));

        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")))
                        .withPromptArgs(Map.of("tone", "brief"));
        ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);

        ChatResponseEvent response = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(response.getUserContext()).isNull();
        assertThat(response.getAttributes()).doesNotContainKey("user_context");
        assertThat(response.getRequestId()).isEqualTo(request.getId());
        assertThat(response.getAttachments()).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void successFailureAndRetryEchoContextWithoutTouchingThePrompt() throws Exception {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("task", "summary");
        context.put("item_id", "42");
        context.put("n", 1);
        context.put("ok", true);
        context.put("tags", List.of("a"));
        Map<String, Object> promptArgs = Map.of("tone", "brief");
        List<ChatMessage> messages = List.of(ChatMessage.user("hi"));

        configureRetryStrategy(1, 0);
        when(mockChatModel.chat(any(), any(), any()))
                .thenThrow(new IllegalStateException("transient"))
                .thenReturn(ChatFixtures.response("done"));
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", messages)
                        .withPromptArgs(promptArgs)
                        .withUserContext(context);
        request.setAttachment("trace", "keep-on-request");
        ChatModelAction.processChatRequestOrToolResponse(request, mockCtx);

        ChatResponseEvent response = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getUserContext()).isEqualTo(context);
        assertThat(response.getRetryCount()).isEqualTo(1);
        assertThat(response.getAttachments()).isEmpty();
        assertThat(response.getRequestId()).isEqualTo(request.getId());

        ArgumentCaptor<List<ChatMessage>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Map<String, Object>> promptCaptor = ArgumentCaptor.forClass(Map.class);
        verify(mockChatModel, times(2))
                .chat(messagesCaptor.capture(), promptCaptor.capture(), any());
        assertThat(promptCaptor.getAllValues()).containsOnly(promptArgs);
        assertThat(messagesCaptor.getAllValues())
                .allSatisfy(sent -> assertThat(sent).containsExactlyElementsOf(messages));

        sentEvents.clear();
        when(mockChatModel.chat(any(), any(), any()))
                .thenThrow(new IllegalStateException("persistent"));
        ChatRequestEvent failing =
                new ChatRequestEvent("test-model", messages)
                        .withPromptArgs(promptArgs)
                        .withUserContext(context);
        ChatModelAction.processChatRequestOrToolResponse(failing, mockCtx);
        ChatResponseEvent failed = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(failed.isFailed()).isTrue();
        assertThat(failed.getError()).contains("persistent");
        assertThat(failed.getUserContext()).isEqualTo(context);
        assertThat(failed.getRequestId()).isEqualTo(failing.getId());
    }

    @Test
    void toolRoundsKeepTheInitialContextAndDoNotCopyItOntoToolRequests() throws Exception {
        configureRetryStrategy(0, 0);
        Map<String, Object> contextA = Map.of("task", "summary", "item_id", "42");
        Map<String, Object> contextB = Map.of("task", "risk_assessment", "item_id", "42");
        Map<String, Object> toolCall =
                Map.of(
                        "id",
                        "call-1",
                        "type",
                        "function",
                        "function",
                        Map.of("name", "lookup", "arguments", Map.of("x", 1)));
        when(mockChatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("", List.of(toolCall)))
                .thenReturn(ChatFixtures.response("", List.of(toolCall)))
                .thenReturn(ChatFixtures.response("risk done"))
                .thenReturn(ChatFixtures.response("summary done"));

        ChatRequestEvent requestA =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("a")))
                        .withPromptArgs(Map.of("who", "a"))
                        .withUserContext(contextA);
        ChatRequestEvent requestB =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("b")))
                        .withPromptArgs(Map.of("who", "b"))
                        .withUserContext(contextB);
        ChatModelAction.processChatRequestOrToolResponse(requestA, mockCtx);
        ChatModelAction.processChatRequestOrToolResponse(requestB, mockCtx);

        ToolRequestEvent toolA = ToolRequestEvent.fromEvent(sentEvents.get(0));
        ToolRequestEvent toolB = ToolRequestEvent.fromEvent(sentEvents.get(1));
        assertThat(toolA.getUserContext()).isNull();
        assertThat(toolB.getUserContext()).isNull();
        assertThat(toolA.getToolCalls().get(0).getInput()).containsExactly(Map.entry("x", 1));
        assertThat(toolA.getAttachments()).isEmpty();

        @SuppressWarnings("unchecked")
        Map<UUID, Map<String, Object>> parked =
                (Map<UUID, Map<String, Object>>) sensoryMemory.get("_TOOL_CALL_CONTEXT").getValue();
        Object checkpointed =
                MAPPER.readValue(
                        MAPPER.writeValueAsBytes(
                                parked.get(toolB.getChatRequestId()).get("user_context")),
                        Object.class);
        parked.get(toolB.getChatRequestId()).put("user_context", checkpointed);

        // Finish B before A. Each final response keeps its own request context.
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(toolB, Map.of("call-1", ToolResponse.text("b"))),
                mockCtx);
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(toolA, Map.of("call-1", ToolResponse.text("a"))),
                mockCtx);

        ChatResponseEvent responseB = ChatResponseEvent.fromEvent(sentEvents.get(2));
        ChatResponseEvent responseA = ChatResponseEvent.fromEvent(sentEvents.get(3));
        assertThat(responseB.getRequestId()).isEqualTo(requestB.getId());
        assertThat(responseB.getUserContext()).isEqualTo(contextB);
        assertThat(responseB.getResponse().getText()).isEqualTo("risk done");
        assertThat(responseA.getRequestId()).isEqualTo(requestA.getId());
        assertThat(responseA.getUserContext()).isEqualTo(contextA);
        assertThat(responseA.getResponse().getText()).isEqualTo("summary done");
        assertThat(responseA.getAttachments()).isEmpty();
    }

    @Test
    void restoredRequestStillEchoesContext() throws Exception {
        configureRetryStrategy(0, 0);
        when(mockChatModel.chat(any(), any(), any())).thenReturn(ChatFixtures.response("ok"));
        Map<String, Object> context = Map.of("task", "summary", "item_id", "42");
        ChatRequestEvent original =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")))
                        .withUserContext(context);
        ChatRequestEvent restored =
                ChatRequestEvent.fromEvent(Event.fromJson(MAPPER.writeValueAsString(original)));

        ChatModelAction.processChatRequestOrToolResponse(restored, mockCtx);

        ChatResponseEvent response = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(response.getRequestId()).isEqualTo(original.getId());
        assertThat(response.getUserContext()).isEqualTo(context);
    }

    @Test
    @SuppressWarnings("unchecked")
    void reusedContextMapKeepsEachResponseSnapshot() throws Exception {
        configureRetryStrategy(0, 0);
        when(mockChatModel.chat(any(), any(), any()))
                .thenReturn(ChatFixtures.response("summary done"))
                .thenReturn(ChatFixtures.response("risk done"));

        Map<String, Object> shared = new LinkedHashMap<>();
        shared.put("task", "summary");
        List<String> tags = new ArrayList<>();
        tags.add("keep");
        shared.put("tags", tags);
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("label", "keep");
        shared.put("meta", nested);

        ChatRequestEvent requestA =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("a")))
                        .withUserContext(shared);
        shared.put("task", "risk");
        tags.add("changed");
        nested.put("label", "changed");
        ChatRequestEvent requestB =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("b")))
                        .withUserContext(shared);

        ChatModelAction.processChatRequestOrToolResponse(requestA, mockCtx);
        ChatModelAction.processChatRequestOrToolResponse(requestB, mockCtx);

        ChatResponseEvent responseA = ChatResponseEvent.fromEvent(sentEvents.get(0));
        ChatResponseEvent responseB = ChatResponseEvent.fromEvent(sentEvents.get(1));
        assertThat(responseA.getRequestId()).isEqualTo(requestA.getId());
        assertThat(responseA.getResponse().getText()).isEqualTo("summary done");
        assertThat(responseA.getUserContext())
                .isEqualTo(
                        Map.of(
                                "task",
                                "summary",
                                "tags",
                                List.of("keep"),
                                "meta",
                                Map.of("label", "keep")));
        assertThat(responseB.getRequestId()).isEqualTo(requestB.getId());
        assertThat(responseB.getResponse().getText()).isEqualTo("risk done");
        assertThat(responseB.getUserContext())
                .isEqualTo(
                        Map.of(
                                "task",
                                "risk",
                                "tags",
                                List.of("keep", "changed"),
                                "meta",
                                Map.of("label", "changed")));
        Map<String, Object> storedA = (Map<String, Object>) responseA.getUserContext();
        assertThat(storedA).isNotSameAs(shared);
        assertThat(storedA.get("tags")).isNotSameAs(tags);
    }

    // --- Helper methods ---

    private static void assertInvocationIdentities(ExecutionReporter reporter, int expectedCalls) {
        Map<String, List<Invocation>> calls = new LinkedHashMap<>();
        for (Invocation report : mockingDetails(reporter).getInvocations()) {
            if (!report.getMethod().getName().startsWith("reportExecution")) {
                continue;
            }
            String executionId = report.getArgument(0);
            assertThat(executionId).isNotBlank();
            calls.computeIfAbsent(executionId, ignored -> new ArrayList<>()).add(report);
        }
        assertThat(calls).hasSize(expectedCalls);
        for (List<Invocation> reports : calls.values()) {
            assertThat(reports).hasSize(2);
            assertThat(reports.get(0).getMethod().getName()).isEqualTo("reportExecutionStarted");
            assertThat(reports.get(1).getMethod().getName())
                    .isIn("reportExecutionSucceeded", "reportExecutionFailed");
            assertThat(reports.get(1).<String>getArgument(1))
                    .isEqualTo(reports.get(0).<String>getArgument(1));
            assertThat(reports.get(1).<String>getArgument(2))
                    .isEqualTo(reports.get(0).<String>getArgument(2));
        }
    }

    private void configureRetryStrategy(int maxRetries, int waitIntervalSec) {
        when(mockCtx.getConfig()).thenReturn(readableConfig(maxRetries, waitIntervalSec));
    }

    private RunnerContext reportingRunnerContext() {
        return mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
    }

    private BaseChatModelSetup configureReportingChatContext(RunnerContext reportingCtx)
            throws Exception {
        BaseChatModelSetup chatModel = mock(BaseChatModelSetup.class);
        MemoryObject memory = createStatefulMemoryObject();

        when(chatModel.getConnectionName()).thenReturn("test-connection");
        when(chatModel.getModel()).thenReturn("configured-model");
        when(reportingCtx.getResource(anyString(), eq(ResourceType.CHAT_MODEL)))
                .thenReturn(chatModel);
        when(reportingCtx.getSensoryMemory()).thenReturn(memory);
        when(reportingCtx.getActionMetricGroup()).thenReturn(mockActionMetricGroup);
        when(reportingCtx.durableExecute(any()))
                .thenAnswer(
                        invocation -> {
                            DurableCallable<?> callable = invocation.getArgument(0);
                            durableCallIds.add(callable.getId());
                            return callable.call();
                        });
        when(reportingCtx.durableExecuteAsync(any()))
                .thenAnswer(
                        invocation -> {
                            DurableCallable<?> callable = invocation.getArgument(0);
                            durableCallIds.add(callable.getId());
                            return new TestDurableFuture<>(callable.getId(), callable::call);
                        });
        doAnswer(inv -> sentEvents.add(inv.getArgument(0))).when(reportingCtx).sendEvent(any());
        when(reportingCtx.getConfig()).thenReturn(readableConfig());
        return chatModel;
    }

    private AgentConfiguration readableConfig() {
        return readableConfig(0, 0);
    }

    private AgentConfiguration readableConfig(int maxRetries, int retryWaitIntervalSec) {
        return readableConfig(maxRetries, retryWaitIntervalSec, false);
    }

    private AgentConfiguration readableConfig(
            int maxRetries, int retryWaitIntervalSec, boolean async) {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.MODEL_MAX_RETRIES, maxRetries);
        config.set(
                AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL,
                Duration.ofSeconds(retryWaitIntervalSec));
        config.set(AgentExecutionOptions.CHAT_ASYNC, async);
        return config;
    }

    /**
     * Creates a stateful MemoryObject backed by a HashMap, supporting isExist/get/set operations
     * needed by the retry stats accumulation logic.
     */
    private static MemoryObject createStatefulMemoryObject() {
        Map<String, Object> store = new HashMap<>();

        MemoryObject memoryObject = mock(MemoryObject.class);

        when(memoryObject.isExist(anyString()))
                .thenAnswer(inv -> store.containsKey(inv.<String>getArgument(0)));

        try {
            when(memoryObject.get(anyString()))
                    .thenAnswer(
                            inv -> {
                                String path = inv.getArgument(0);
                                Object value = store.get(path);
                                if (value == null) {
                                    throw new Exception("Path not found: " + path);
                                }
                                MemoryObject valueObj = mock(MemoryObject.class);
                                when(valueObj.getValue()).thenReturn(value);
                                return valueObj;
                            });

            when(memoryObject.set(anyString(), any()))
                    .thenAnswer(
                            inv -> {
                                store.put(inv.getArgument(0), inv.getArgument(1));
                                return null;
                            });
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        return memoryObject;
    }
}
