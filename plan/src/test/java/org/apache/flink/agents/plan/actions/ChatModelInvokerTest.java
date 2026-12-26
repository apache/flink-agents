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
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.configuration.ReadableConfiguration;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.hooks.CallRejectedException;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.plan.ChatFixtures;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tests for {@link ChatModelInvoker}. */
class ChatModelInvokerTest {

    @Test
    void hookFailuresSurviveSerializationAndSkipRetries() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        for (boolean finalTurn : List.of(false, true)) {
            for (RuntimeException error :
                    List.of(
                            new CallRejectedException("denied"),
                            new HookExecutionException(
                                    "broken", new IllegalArgumentException("bad input")),
                            new HookExecutionException(null, null),
                            UncapturableException.wrap(
                                    new IllegalStateException("framework failure")))) {
                RunnerContext ctx = mock(RunnerContext.class);
                when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
                BaseChatModelSetup model = mock(BaseChatModelSetup.class);
                ReadableConfiguration config = mock(ReadableConfiguration.class);
                when(ctx.getConfig()).thenReturn(config);
                when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
                when(ctx.getResource("model", ResourceType.CHAT_MODEL)).thenReturn(model);
                when(model.chat(any(List.class), any(Map.class), any(Map.class))).thenThrow(error);
                when(model.chat(any(List.class), any(List.class), any(Map.class), any()))
                        .thenThrow(error);
                when(model.prepareRequestMessages(any(), any())).thenReturn(List.of());
                when(ctx.durableExecute(any()))
                        .thenAnswer(
                                invocation -> {
                                    DurableCallable<?> call = invocation.getArgument(0);
                                    return mapper.readValue(
                                            mapper.writeValueAsBytes(call.call()),
                                            call.getResultClass());
                                });
                Executable invoke =
                        () ->
                                ChatModelInvoker.chatWithRetries(
                                        UUID.randomUUID(),
                                        "model",
                                        "call",
                                        List.of(),
                                        Map.of(),
                                        null,
                                        false,
                                        ctx,
                                        3,
                                        0L,
                                        finalTurn);
                if (error instanceof UncapturableException) {
                    assertSame(error, assertThrows(UncapturableException.class, invoke));
                } else {
                    ChatModelInvoker.ChatAttemptFailed failure =
                            assertThrows(ChatModelInvoker.ChatAttemptFailed.class, invoke);
                    assertEquals(0, failure.retryCount);
                    assertEquals(error.getClass(), failure.error.getClass());
                    assertEquals(
                            ChatModelInvoker.errorText(error),
                            ChatModelInvoker.errorText(failure.error));
                }
                verify(ctx, times(1)).durableExecute(any());
            }
        }
    }

    @AfterEach
    void clearInterruptStatus() {
        // Prevents a leftover interrupt flag (e.g. if the assertion below the interruption test
        // ever fails before consuming it) from failing an unrelated later test's real Thread.sleep
        // backoff with a spurious InterruptedException.
        Thread.interrupted();
    }

    @Test
    void testChatWithRetriesDoesNotRetryOnInterruption() throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        BaseChatModelSetup chatModel = mock(BaseChatModelSetup.class);
        ReadableConfiguration config = mock(ReadableConfiguration.class);
        when(ctx.getConfig()).thenReturn(config);
        when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
        when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(chatModel);
        when(ctx.getActionMetricGroup()).thenReturn(mock(FlinkAgentsMetricGroup.class));
        when(ctx.durableExecute(any())).thenThrow(new InterruptedException("cancelled"));

        // Clear any interrupt status left over from a previous test before asserting on it below.
        Thread.interrupted();

        assertThrows(
                InterruptedException.class,
                () ->
                        ChatModelInvoker.chatWithRetries(
                                UUID.randomUUID(),
                                "test-model",
                                "durable-call-id",
                                List.of(),
                                Map.of(),
                                null,
                                ctx,
                                3,
                                0L));

        // Only the first attempt should have run: retry backoff must not consume more attempts
        // after a cancellation interrupts the call.
        verify(ctx, times(1)).durableExecute(any());
        assertTrue(Thread.interrupted(), "interrupt status should be restored on the thread");
    }

    @Test
    void durableInfrastructureFailureIsNotRetriedOrConverted() throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        ReadableConfiguration config = mock(ReadableConfiguration.class);
        when(ctx.getConfig()).thenReturn(config);
        when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
        when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(model);
        IllegalStateException failure = new IllegalStateException("state persistence failed");
        when(ctx.durableExecute(any())).thenThrow(failure);
        assertSame(
                failure,
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                ChatModelInvoker.chatWithRetries(
                                        UUID.randomUUID(),
                                        "test-model",
                                        "chat",
                                        List.of(),
                                        Map.of(),
                                        null,
                                        ctx,
                                        3,
                                        0L)));
        verify(ctx, times(1)).durableExecute(any());
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void budgetStateWriteFailureIsNotRetriedOrConverted(boolean finalTurn) throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        ReadableConfiguration config = mock(ReadableConfiguration.class);
        when(ctx.getConfig()).thenReturn(config);
        when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
        when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(model);
        when(ctx.durableExecute(any()))
                .thenReturn(
                        new ChatModelInvoker.InvocationOutcome(
                                ChatFixtures.response("done"), null));
        IllegalStateException failure = new IllegalStateException("budget state write failed");
        try (var budgets = org.mockito.Mockito.mockStatic(ReActLoopBudgetUtils.class)) {
            budgets.when(() -> ReActLoopBudgetUtils.updateTokenBudgetState(any(), any(), any()))
                    .thenThrow(failure);
            assertSame(
                    failure,
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    ChatModelInvoker.chatWithRetries(
                                            UUID.randomUUID(),
                                            "test-model",
                                            "chat",
                                            List.of(),
                                            Map.of(),
                                            null,
                                            false,
                                            ctx,
                                            3,
                                            0L,
                                            finalTurn)));
            verify(ctx).durableExecute(any());
        }
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void truncatedSoftFinalizationStillUsesConfiguredRetries(boolean nativeSchema)
            throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        ReadableConfiguration config = mock(ReadableConfiguration.class);
        when(ctx.getConfig()).thenReturn(config);
        when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
        when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(model);
        when(model.willApplyNativeStructuredOutput(any())).thenReturn(nativeSchema);
        when(ctx.durableExecute(any()))
                .thenReturn(
                        new ChatModelInvoker.InvocationOutcome(
                                ChatFixtures.response(
                                        "unfinished", Map.of("finish_reason", "length")),
                                null));
        ChatModelInvoker.ChatAttemptFailed failure =
                assertThrows(
                        ChatModelInvoker.ChatAttemptFailed.class,
                        () ->
                                ChatModelInvoker.chatWithRetries(
                                        UUID.randomUUID(),
                                        "test-model",
                                        "chat",
                                        List.of(),
                                        Map.of(),
                                        nativeSchema ? Map.class : null,
                                        false,
                                        ctx,
                                        1,
                                        0L,
                                        true));
        assertTrue(failure.error.getMessage().contains("truncated"));
        assertEquals(1, failure.retryCount);
        verify(ctx, times(2)).durableExecute(any());
    }

    @Test
    void providerFailureReplaysFromSerializedOutcome() throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        ReadableConfiguration config = mock(ReadableConfiguration.class);
        when(ctx.getConfig()).thenReturn(config);
        when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
        when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(model);
        when(model.chat(any(), any(), any()))
                .thenThrow(new IllegalArgumentException("invalid model"));
        ObjectMapper mapper = new ObjectMapper();
        byte[][] stored = new byte[1][];
        when(ctx.durableExecute(any()))
                .thenAnswer(
                        inv -> {
                            DurableCallable<?> callable = inv.getArgument(0);
                            if (stored[0] == null) {
                                stored[0] = mapper.writeValueAsBytes(callable.call());
                            }
                            return mapper.readValue(stored[0], callable.getResultClass());
                        });
        for (int replay = 0; replay < 2; replay++) {
            ChatModelInvoker.ChatAttemptFailed failure =
                    assertThrows(
                            ChatModelInvoker.ChatAttemptFailed.class,
                            () ->
                                    ChatModelInvoker.chatWithRetries(
                                            UUID.randomUUID(),
                                            "test-model",
                                            "chat",
                                            List.of(),
                                            Map.of(),
                                            null,
                                            ctx,
                                            0,
                                            0L));
            assertTrue(
                    ChatModelInvoker.errorText(failure.error)
                            .contains("IllegalArgumentException: invalid model"));
        }
        verify(model, times(1)).chat(any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"1500,3", "500,0", "-1500,0", "0,0"})
    void retriesTruncateBeforeExponentialBackoff(long micros, long totalMillis) throws Exception {
        RunnerContext ctx = syncContext(mock(BaseChatModelSetup.class));
        when(ctx.getConfig().get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL))
                .thenReturn(Duration.ofNanos(micros * 1000));
        when(ctx.durableExecute(any()))
                .thenReturn(new ChatModelInvoker.InvocationOutcome(null, "transient"));
        ChatModelInvoker.ChatAttemptFailed failure =
                assertThrows(
                        ChatModelInvoker.ChatAttemptFailed.class,
                        () ->
                                ChatModelInvoker.chatWithRetries(
                                        UUID.randomUUID(),
                                        "test-model",
                                        "chat",
                                        List.of(),
                                        Map.of(),
                                        null,
                                        ctx,
                                        2,
                                        ChatModelInvoker.configuredRetryWaitMillis(ctx)));
        assertEquals(2, failure.retryCount);
        assertEquals(totalMillis, failure.totalRetryWaitMs);
        verify(ctx, times(3)).durableExecute(any());
    }

    @Test
    void testChatWithRetriesRestoresInterruptFlagFromRetryBackoffSleep() throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        BaseChatModelSetup chatModel = mock(BaseChatModelSetup.class);
        ReadableConfiguration config = mock(ReadableConfiguration.class);
        when(ctx.getConfig()).thenReturn(config);
        when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
        when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(chatModel);
        when(ctx.getActionMetricGroup()).thenReturn(mock(FlinkAgentsMetricGroup.class));
        // The interrupt fires from within the retry backoff's Thread.sleep, not from the call
        // itself: set the flag first so Thread.sleep throws immediately, at no wall-clock cost.
        when(ctx.durableExecute(any()))
                .thenAnswer(
                        invocation -> {
                            Thread.currentThread().interrupt();
                            return new ChatModelInvoker.InvocationOutcome(
                                    null, "transient failure");
                        });

        assertThrows(
                InterruptedException.class,
                () ->
                        ChatModelInvoker.chatWithRetries(
                                UUID.randomUUID(),
                                "test-model",
                                "durable-call-id",
                                List.of(),
                                Map.of(),
                                null,
                                ctx,
                                1,
                                1000L));

        // Only the first attempt should have run: the sleep before the retry throws before a
        // second call is made.
        verify(ctx, times(1)).durableExecute(any());
        // This is the only assertion that distinguishes the fix from the pre-fix code: the
        // InterruptedException/times(1) shape above passes either way, since Thread.sleep still
        // aborts the retry loop on both. Only the restored flag proves the backoff sleep's catch
        // block restores it instead of leaving it cleared.
        assertTrue(Thread.interrupted(), "interrupt status should be restored on the thread");
    }

    @Test
    void testChatWithRetriesRetriesOnOrdinaryFailure() throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        BaseChatModelSetup chatModel = mock(BaseChatModelSetup.class);
        ReadableConfiguration config = mock(ReadableConfiguration.class);
        when(ctx.getConfig()).thenReturn(config);
        when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
        when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(chatModel);
        when(ctx.getActionMetricGroup()).thenReturn(mock(FlinkAgentsMetricGroup.class));
        when(ctx.durableExecute(any()))
                .thenReturn(new ChatModelInvoker.InvocationOutcome(null, "transient failure"));

        assertThrows(
                ChatModelInvoker.ChatAttemptFailed.class,
                () ->
                        ChatModelInvoker.chatWithRetries(
                                UUID.randomUUID(),
                                "test-model",
                                "durable-call-id",
                                List.of(),
                                Map.of(),
                                null,
                                ctx,
                                2,
                                0L));

        // An ordinary failure must still consume the full retry budget (initial attempt + 2
        // retries), confirming the interruption fix doesn't disturb normal retry behavior.
        verify(ctx, times(3)).durableExecute(any());
    }

    private static RunnerContext syncContext(BaseChatModelSetup model) throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        ReadableConfiguration config = mock(ReadableConfiguration.class);
        when(ctx.getConfig()).thenReturn(config);
        when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
        when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(model);
        return ctx;
    }

    @Test
    void gateFailureIsTheCandidateFailingBeforeAnyModelCall() throws Exception {
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        RunnerContext ctx = syncContext(model);
        IllegalArgumentException infeasible = new IllegalArgumentException("NATIVE infeasible");
        when(model.willApplyNativeStructuredOutput(Map.class)).thenThrow(infeasible);

        ChatModelInvoker.ChatAttemptFailed failure =
                assertThrows(
                        ChatModelInvoker.ChatAttemptFailed.class,
                        () ->
                                ChatModelInvoker.chatWithRetries(
                                        UUID.randomUUID(),
                                        "test-model",
                                        "chat",
                                        List.of(),
                                        Map.of(),
                                        Map.class,
                                        ctx,
                                        2,
                                        0L));

        assertSame(infeasible, failure.error);
        assertSame(model, failure.chatModel);
        assertEquals("test-model", failure.model);
        assertEquals(0, failure.retryCount);
        verify(ctx, never()).durableExecute(any());
        verify(model, never()).chat(any(), any(), any());
    }

    @Test
    void gateCancellationPropagatesUnconverted() throws Exception {
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        RunnerContext ctx = syncContext(model);
        CancellationException cancelled = new CancellationException("cancelled");
        when(model.willApplyNativeStructuredOutput(Map.class)).thenThrow(cancelled);

        assertSame(
                cancelled,
                assertThrows(
                        CancellationException.class,
                        () ->
                                ChatModelInvoker.chatWithRetries(
                                        UUID.randomUUID(),
                                        "test-model",
                                        "chat",
                                        List.of(),
                                        Map.of(),
                                        Map.class,
                                        ctx,
                                        2,
                                        0L)));
        verify(ctx, never()).durableExecute(any());
    }

    @Test
    void finalizationDurableInfrastructureFailureIsNotRetriedOrConverted() throws Exception {
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        RunnerContext ctx = syncContext(model);
        when(model.willApplyNativeStructuredOutput(Map.class)).thenReturn(true);
        when(model.chat(any(), any(), any())).thenReturn(ChatFixtures.response("the answer"));
        IllegalStateException failure = new IllegalStateException("state persistence failed");
        when(ctx.durableExecute(any()))
                .thenAnswer(
                        inv -> {
                            DurableCallable<?> callable = inv.getArgument(0);
                            if (callable.getId().endsWith(":final")) {
                                throw failure;
                            }
                            return callable.call();
                        });

        assertSame(
                failure,
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                ChatModelInvoker.chatWithRetries(
                                        UUID.randomUUID(),
                                        "test-model",
                                        "chat",
                                        List.of(ChatMessage.user("hi")),
                                        Map.of(),
                                        Map.class,
                                        ctx,
                                        3,
                                        0L)));
        verify(ctx, times(2)).durableExecute(any());
        verify(model, never()).chat(any(), any(), any(), any());
    }

    /**
     * Contract: the runtime matches durable records by call id in call order, so a recovered native
     * attempt, retries included, replays every model call from its record.
     */
    @Test
    void recoveredNativeAttemptReplaysEveryCallFromItsRecord() throws Exception {
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        RunnerContext ctx = syncContext(model);
        when(model.willApplyNativeStructuredOutput(Map.class)).thenReturn(true);
        when(model.chat(any(), any(), any())).thenReturn(ChatFixtures.response("the answer is 42"));
        when(model.chat(any(), any(), any(), any()))
                .thenReturn(
                        ChatFixtures.response("not-json"),
                        ChatFixtures.response("{\"answer\":\"42\"}"));
        ObjectMapper mapper = new ObjectMapper();
        List<String> recordedIds = new ArrayList<>();
        List<byte[]> recordedResults = new ArrayList<>();
        int[] next = {0};
        boolean[] replaying = {false};
        when(ctx.durableExecute(any()))
                .thenAnswer(
                        inv -> {
                            DurableCallable<?> callable = inv.getArgument(0);
                            if (replaying[0]) {
                                int index = next[0]++;
                                assertEquals(recordedIds.get(index), callable.getId());
                                return mapper.readValue(
                                        recordedResults.get(index), callable.getResultClass());
                            }
                            recordedIds.add(callable.getId());
                            recordedResults.add(mapper.writeValueAsBytes(callable.call()));
                            return mapper.readValue(
                                    recordedResults.get(recordedResults.size() - 1),
                                    callable.getResultClass());
                        });

        ChatModelInvoker.ChatAttemptResult first =
                ChatModelInvoker.chatWithRetries(
                        UUID.randomUUID(),
                        "test-model",
                        "chat",
                        List.of(ChatMessage.user("hi")),
                        Map.of(),
                        Map.class,
                        ctx,
                        1,
                        0L);
        assertEquals(List.of("chat", "chat:final", "chat", "chat:final"), recordedIds);

        replaying[0] = true;
        ChatModelInvoker.ChatAttemptResult replayed =
                ChatModelInvoker.chatWithRetries(
                        UUID.randomUUID(),
                        "test-model",
                        "chat",
                        List.of(ChatMessage.user("hi")),
                        Map.of(),
                        Map.class,
                        ctx,
                        1,
                        0L);

        assertEquals(4, next[0]);
        verify(model, times(2)).chat(any(), any(), any());
        verify(model, times(2)).chat(any(), any(), any(), any());
        assertEquals(1, replayed.retryCount);
        assertEquals(first.response.getText(), replayed.response.getText());
        assertEquals(Map.of("answer", "42"), replayed.structuredOutput);
        assertEquals(first.structuredOutput, replayed.structuredOutput);
    }

    @Test
    void providerCancellationStopsRetriesWithoutBecomingABusinessOutcome() throws Exception {
        List<Exception> failures =
                List.of(
                        new RuntimeException(new java.nio.channels.ClosedByInterruptException()),
                        new RuntimeException(new InterruptedException()),
                        new CancellationException(),
                        new RuntimeException(new CancellationException()));
        for (int index = 0; index < failures.size(); index++) {
            Exception failure = failures.get(index);
            RunnerContext ctx = mock(RunnerContext.class);
            when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
            BaseChatModelSetup model = mock(BaseChatModelSetup.class);
            ReadableConfiguration config = mock(ReadableConfiguration.class);
            when(ctx.getConfig()).thenReturn(config);
            when(config.get(AgentExecutionOptions.CHAT_ASYNC)).thenReturn(false);
            when(ctx.getResource("test-model", ResourceType.CHAT_MODEL)).thenReturn(model);
            when(ctx.getActionMetricGroup()).thenReturn(mock(FlinkAgentsMetricGroup.class));
            when(model.chat(any(), any(), any())).thenThrow(failure);
            when(ctx.durableExecute(any()))
                    .thenAnswer(
                            invocation -> ((DurableCallable<?>) invocation.getArgument(0)).call());
            try {
                assertSame(
                        failure,
                        assertThrows(
                                Exception.class,
                                () ->
                                        ChatModelInvoker.chatWithRetries(
                                                UUID.randomUUID(),
                                                "test-model",
                                                "chat",
                                                List.of(),
                                                Map.of(),
                                                null,
                                                ctx,
                                                3,
                                                0L)));
                verify(model, times(1)).chat(any(), any(), any());
                assertEquals(index < 2, Thread.interrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    // ---- errorText cause-chain tests ----

    /**
     * Verifies that {@link ChatModelInvoker#errorText} traverses the full cause chain, not just the
     * immediate cause.
     *
     * <p>Provider integrations typically wrap SDK exceptions, which themselves wrap transport-level
     * exceptions. For example:
     *
     * <pre>
     * RuntimeException("Failed to call API.")
     *   → RuntimeException("Request failed")
     *     → SocketTimeoutException("read timed out")
     * </pre>
     *
     * The underlying reason ("read timed out") must appear in the error text so it survives
     * persistence in an InvocationOutcome.
     */
    @Test
    void testErrorTextTraversesFullCauseChain() {
        Exception nested =
                new RuntimeException(
                        "Failed to call API.",
                        new RuntimeException(
                                "Request failed", new SocketTimeoutException("read timed out")));

        String text = ChatModelInvoker.errorText(nested);

        assertTrue(text.contains("Failed to call API."), "top-level message present");
        assertTrue(text.contains("Request failed"), "intermediate cause present");
        assertTrue(text.contains("SocketTimeoutException"), "root cause type present");
        assertTrue(text.contains("read timed out"), "root cause message present");
    }

    /**
     * Verifies that the error text produced from a nested exception chain survives JSON round-trip,
     * simulating the durable replay path where InvocationOutcome is serialized and deserialized.
     */
    @Test
    void testErrorTextSurvivesSerialization() throws Exception {
        Exception nested =
                new RuntimeException(
                        "Failed to call API.",
                        new RuntimeException(
                                "Request failed", new SocketTimeoutException("read timed out")));

        String text = ChatModelInvoker.errorText(nested);

        // Simulate persistence: serialize as JSON and read back
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(text);
        String replayed = mapper.readValue(json, String.class);

        assertEquals(text, replayed, "error text survives JSON round-trip");
        assertTrue(replayed.contains("read timed out"), "root cause preserved after replay");
    }

    /**
     * Verifies that {@link ChatModelInvoker#errorText} terminates when the cause chain contains a
     * cycle, rather than looping indefinitely.
     */
    @Test
    void testErrorTextHandlesCircularCauseChain() {
        RuntimeException a = new RuntimeException("outer");
        RuntimeException b = new RuntimeException("inner");
        a.initCause(b);
        b.initCause(a); // circular: a → b → a

        String text = ChatModelInvoker.errorText(a);

        assertTrue(text.contains("outer"), "outer message present");
        assertTrue(text.contains("inner"), "inner message present");
        // Each message should appear at most once despite the cycle
        assertEquals(1, text.split("outer").length - 1, "outer appears exactly once");
        assertEquals(1, text.split("inner").length - 1, "inner appears exactly once");
    }
}
