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
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.configuration.ReadableConfiguration;
import org.apache.flink.agenticstreams.api.context.AsyncFuture;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.Outcome;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ToolRequestEvent;
import org.apache.flink.agenticstreams.api.event.ToolResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolExecutionMetadataProvider;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.api.trace.ToolExecutionMetadataKeys;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.ChatFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.invocation.Invocation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** Tests for tool-call execution reports. */
class ToolCallActionReportTest {

    @ParameterizedTest
    @ValueSource(strings = {"search", "_subagent_reviewer"})
    void rejectsDisabledCallableBeforeResourceLookup(String name) throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource("selected-model", ResourceType.CHAT_MODEL))
                .thenReturn(ChatFixtures.modelWithCallables());
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        ToolRequestEvent request =
                new ToolRequestEvent(
                        "selected-model",
                        List.of(
                                new org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock(
                                        "call-1", name, Map.of())));
        ToolCallAction.processToolRequest(request, ctx);
        ArgumentCaptor<Event> response = ArgumentCaptor.forClass(Event.class);
        verify(ctx).sendEvent(response.capture());
        assertThat(
                        ChatFixtures.responseFor(
                                        ((ToolResponseEvent) response.getValue()), "call-1")
                                .getError())
                .isEqualTo("Tool '" + name + "' is not enabled for model 'selected-model'.");
        verify(ctx, never()).getResource(name, ResourceType.TOOL);
        verify(ctx, never()).getResource("reviewer", ResourceType.AGENT);
        verify(ctx, never()).durableExecute(any());
    }

    @Test
    void processToolRequestReportsEachToolCall() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        List<Event> sentEvents = new ArrayList<>();
        Tool tool =
                new ReportingTool(
                        ToolType.MCP,
                        Map.of(ToolExecutionMetadataKeys.MCP_SERVER, "search-server"),
                        ToolResponse.text("ok"));
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        when(ctx.<ToolResponse>durableExecute(any()))
                .thenAnswer(
                        invocation -> {
                            DurableCallable<ToolResponse> callable = invocation.getArgument(0);
                            assertThat(callable.getId()).isEqualTo("tool-call:call-1");
                            return callable.call();
                        });
        doAnswer(inv -> sentEvents.add(inv.getArgument(0))).when(ctx).sendEvent(any());

        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "search");
        function.put("arguments", Map.of("query", "flink"));
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("id", "call-1");
        toolCall.put("function", function);
        ToolRequestEvent request = ChatFixtures.request("test-model", List.of(toolCall));

        ToolCallAction.processToolRequest(request, ctx);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ToolExecutionMetadataKeys.TOOL_REQUEST_EVENT_ID, request.getId().toString());
        metadata.put(ToolExecutionMetadataKeys.TOOL_CALL_ID, "call-1");
        metadata.put(ToolExecutionMetadataKeys.TOOL_TYPE, ToolType.MCP.getValue());
        metadata.put(ToolExecutionMetadataKeys.MCP_SERVER, "search-server");
        ExecutionReporter reporter = (ExecutionReporter) ctx;
        verify(reporter)
                .reportExecutionCreated(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        eq(metadata));
        ArgumentCaptor<String> startedAt = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> finishedAt = ArgumentCaptor.forClass(String.class);
        verify(reporter)
                .reportExecutionStartedAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        eq(metadata),
                        startedAt.capture());
        verify(reporter)
                .reportExecutionSucceededAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        eq(metadata),
                        finishedAt.capture());
        assertThat(Instant.parse(finishedAt.getValue()))
                .isAfterOrEqualTo(Instant.parse(startedAt.getValue()));

        assertThat(sentEvents).hasSize(1);
        assertThat(sentEvents.get(0)).isInstanceOf(ToolResponseEvent.class);
        assertReportIdentities(reporter);
    }

    @Test
    void processToolRequestMarksErrorResponseAsFailed() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        List<Event> sentEvents = new ArrayList<>();
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any())).thenReturn(ToolResponse.error("tool rejected request"));
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        when(ctx.<ToolResponse>durableExecute(any()))
                .thenAnswer(inv -> inv.<DurableCallable<ToolResponse>>getArgument(0).call());
        doAnswer(inv -> sentEvents.add(inv.getArgument(0))).when(ctx).sendEvent(any());

        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "search");
        function.put("arguments", Map.of("query", "flink"));
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("id", "call-1");
        toolCall.put("function", function);
        ToolRequestEvent request = ChatFixtures.request("test-model", List.of(toolCall));

        ToolCallAction.processToolRequest(request, ctx);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ToolExecutionMetadataKeys.TOOL_REQUEST_EVENT_ID, request.getId().toString());
        metadata.put(ToolExecutionMetadataKeys.TOOL_CALL_ID, "call-1");
        ExecutionReporter reporter = (ExecutionReporter) ctx;
        verify(reporter)
                .reportExecutionFailedAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        eq(metadata),
                        any(Throwable.class),
                        eq(ExecutionReporter.ProblemCategories.TOOL_CALL_FAILED),
                        anyString());
        verify(reporter, never())
                .reportExecutionSucceededAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());

        ToolResponseEvent responseEvent = (ToolResponseEvent) sentEvents.get(0);
        assertThat(ChatFixtures.responseFor(responseEvent, "call-1").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(responseEvent, "call-1").getError())
                .isEqualTo("tool rejected request");
    }

    @Test
    void sequentialToolErrorReportsFailureAndRethrows() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        AssertionError failure = new AssertionError("tool died");
        when(tool.call(any())).thenThrow(failure);
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        when(ctx.<ToolResponse>durableExecute(any()))
                .thenAnswer(inv -> inv.<DurableCallable<ToolResponse>>getArgument(0).call());

        assertThatThrownBy(
                        () ->
                                ToolCallAction.processToolRequest(
                                        ChatFixtures.request(
                                                "test-model", List.of(toolCall("call-1"))),
                                        ctx))
                .isSameAs(failure);

        assertReports(ctx, List.of("call-1"), List.of(), List.of("call-1"));
        verify((ExecutionReporter) ctx)
                .reportExecutionFailedAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap(),
                        eq(failure),
                        eq(ExecutionReporter.ProblemCategories.TOOL_CALL_FAILED),
                        anyString());
        verify(ctx, never()).sendEvent(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void parallelToolErrorReportsUnresolvedCallsAndRethrows(boolean wrappedByFuture)
            throws Exception {
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        AssertionError failure = new AssertionError("tool died");
        when(tool.call(any())).thenThrow(failure);
        RunnerContext ctx = parallelContext(tool);
        if (wrappedByFuture) {
            stubParallelExecution(
                    ctx,
                    callables -> {
                        CompletableFuture<Outcome<ToolResponse>> first =
                                CompletableFuture.supplyAsync(
                                        () -> {
                                            try {
                                                return Outcome.success(callables.get(0).call());
                                            } catch (Exception e) {
                                                return Outcome.failure(e);
                                            }
                                        });
                        return List.of(first.join());
                    });
        }

        assertThatThrownBy(() -> ToolCallAction.processToolRequest(parallelRequest(), ctx))
                .isSameAs(failure);

        assertReports(ctx, List.of("call-1"), List.of(), List.of("call-1", "call-2", "call-3"));
        verify((ExecutionReporter) ctx, times(3))
                .reportExecutionFailedAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap(),
                        eq(failure),
                        eq(ExecutionReporter.ProblemCategories.TOOL_CALL_FAILED),
                        anyString());
        verify(ctx, never()).sendEvent(any());
    }

    @Test
    void missingToolReportsCreationAndFailureWithoutStart() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        when(ctx.getResource("missing", ResourceType.TOOL))
                .thenThrow(new IllegalArgumentException("Tool does not exist."));
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "missing");
        function.put("arguments", Map.of());
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("id", "call-1");
        toolCall.put("function", function);

        ToolCallAction.processToolRequest(
                ChatFixtures.request("test-model", List.of(toolCall)), ctx);

        ExecutionReporter reporter = (ExecutionReporter) ctx;
        ArgumentCaptor<Map<String, Object>> createdMetadata = ArgumentCaptor.forClass(Map.class);
        verify(reporter)
                .reportExecutionCreated(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("missing"),
                        createdMetadata.capture());
        verify(reporter)
                .reportExecutionFailed(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("missing"),
                        eq(createdMetadata.getValue()),
                        any(Throwable.class),
                        eq(ExecutionReporter.ProblemCategories.TOOL_CALL_FAILED));
        verify(reporter, never())
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());
        assertReportIdentities(reporter);
    }

    @Test
    void parallelToolCallsReportIndependentOutcomes() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        List<Event> sentEvents = new ArrayList<>();
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any()))
                .thenAnswer(
                        invocation -> {
                            String query =
                                    invocation
                                            .<ToolParameters>getArgument(0)
                                            .getParameter("query", String.class);
                            if ("call-2".equals(query)) {
                                throw new IllegalStateException("call-2 failed");
                            }
                            if ("call-3".equals(query)) {
                                return ToolResponse.error("call-3 rejected");
                            }
                            return ToolResponse.text("ok");
                        });
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig(true, 3));
        stubParallelExecution(ctx, ToolCallActionReportTest::executeAll);
        doAnswer(inv -> sentEvents.add(inv.getArgument(0))).when(ctx).sendEvent(any());

        ToolCallAction.processToolRequest(
                ChatFixtures.request(
                        "test-model",
                        List.of(toolCall("call-1"), toolCall("call-2"), toolCall("call-3"))),
                ctx);

        ExecutionReporter reporter = (ExecutionReporter) ctx;
        verify(reporter, times(3))
                .reportExecutionCreated(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap());
        verify(reporter, times(3))
                .reportExecutionStartedAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap(),
                        anyString());
        verify(reporter)
                .reportExecutionSucceededAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap(),
                        anyString());
        verify(reporter, times(2))
                .reportExecutionFailedAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap(),
                        any(Throwable.class),
                        eq(ExecutionReporter.ProblemCategories.TOOL_CALL_FAILED),
                        anyString());

        ToolResponseEvent response = (ToolResponseEvent) sentEvents.get(0);
        assertThat(response.getResponses())
                .extracting(ToolResponse::getCallId, ToolResponse::isSuccess)
                .containsExactly(
                        tuple("call-1", true), tuple("call-2", false), tuple("call-3", false));
        assertThat(ChatFixtures.responseFor(response, "call-2").getError())
                .isEqualTo("call-2 failed");
        assertThat(ChatFixtures.responseFor(response, "call-3").getError())
                .isEqualTo("call-3 rejected");
    }

    @Test
    void parallelToolCallsReportTheirOwnCompletionTimestamps() throws Exception {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        Instant firstFinishedAt = base.plusMillis(20);
        Instant secondFinishedAt = base.plusMillis(150);
        AtomicReference<Instant> now = new AtomicReference<>(base);
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any()))
                .thenAnswer(
                        invocation -> {
                            String callId =
                                    invocation
                                            .<ToolParameters>getArgument(0)
                                            .getParameter("query", String.class);
                            now.set("call-1".equals(callId) ? firstFinishedAt : secondFinishedAt);
                            return ToolResponse.text("ok");
                        });
        RunnerContext ctx = parallelContext(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig(true, 2));
        stubParallelExecution(
                ctx,
                callables -> {
                    now.set(base);
                    ToolResponse first = callables.get(0).call();
                    now.set(base.plusMillis(100));
                    ToolResponse second = callables.get(1).call();
                    return List.of(Outcome.success(first), Outcome.success(second));
                });

        try (MockedStatic<Instant> clock = mockStatic(Instant.class)) {
            clock.when(Instant::now).thenAnswer(invocation -> now.get());
            ToolCallAction.processToolRequest(
                    ChatFixtures.request(
                            "test-model", List.of(toolCall("call-1"), toolCall("call-2"))),
                    ctx);
        }

        ArgumentCaptor<Map<String, Object>> metadata = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<String> timestamp = ArgumentCaptor.forClass(String.class);
        verify((ExecutionReporter) ctx, times(2))
                .reportExecutionSucceededAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        metadata.capture(),
                        timestamp.capture());
        Map<String, String> terminalTimestamps = new LinkedHashMap<>();
        for (int i = 0; i < metadata.getAllValues().size(); i++) {
            terminalTimestamps.put(
                    String.valueOf(
                            metadata.getAllValues()
                                    .get(i)
                                    .get(ToolExecutionMetadataKeys.TOOL_CALL_ID)),
                    timestamp.getAllValues().get(i));
        }
        assertThat(terminalTimestamps)
                .containsEntry("call-1", firstFinishedAt.toString())
                .containsEntry("call-2", secondFinishedAt.toString());
    }

    @Test
    void responseProcessingFailureDoesNotRepeatCompletedOccurrences() throws Exception {
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any()))
                .thenAnswer(
                        invocation ->
                                "call-2"
                                                .equals(
                                                        invocation
                                                                .<ToolParameters>getArgument(0)
                                                                .getParameter(
                                                                        "query", String.class))
                                        ? null
                                        : ToolResponse.text("ok"));
        RunnerContext ctx = parallelContext(tool);

        ToolCallAction.processToolRequest(parallelRequest(), ctx);

        assertReports(
                ctx,
                List.of("call-1", "call-2", "call-3"),
                List.of("call-1", "call-3"),
                List.of("call-2"));
        ArgumentCaptor<Event> event = ArgumentCaptor.forClass(Event.class);
        verify(ctx).sendEvent(event.capture());
        List<ToolResponse> responses = ((ToolResponseEvent) event.getValue()).getResponses();
        assertThat(responses)
                .extracting(ToolResponse::isSuccess)
                .containsExactly(true, false, true);
        assertThat(responses.get(1).getError()).isEqualTo("Tool returned a null response.");
        assertThat(responses.get(1).getText()).isEqualTo("Tool search execution failed.");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void durableFailureIsReportedAsToolFailure(boolean async) throws Exception {
        IllegalStateException failure = new IllegalStateException("persist failed");
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any())).thenReturn(ToolResponse.text("ok"));
        RunnerContext ctx = parallelContext(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig(async, 1));
        when(ctx.<ToolResponse>durableExecute(any()))
                .thenAnswer(
                        invocation -> {
                            invocation.<DurableCallable<ToolResponse>>getArgument(0).call();
                            throw failure;
                        });
        doAnswer(
                        invocation -> {
                            invocation.<DurableCallable<ToolResponse>>getArgument(0).call();
                            throw failure;
                        })
                .when(ctx)
                .durableExecuteAsync(any());

        ToolCallAction.processToolRequest(parallelRequest(), ctx);

        assertReports(
                ctx,
                List.of("call-1", "call-2", "call-3"),
                List.of(),
                List.of("call-1", "call-2", "call-3"));
        verify((ExecutionReporter) ctx, times(3))
                .reportExecutionFailedAt(
                        anyString(),
                        anyString(),
                        anyString(),
                        anyMap(),
                        eq(failure),
                        anyString(),
                        anyString());
        assertBusinessResponsesFailed(ctx);
    }

    @Test
    void parallelDurableFailureIsReportedForItsToolCall() throws Exception {
        IllegalStateException failure = new IllegalStateException("persist failed");
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any())).thenReturn(ToolResponse.text("ok"));
        RunnerContext ctx = parallelContext(tool);
        stubParallelExecution(
                ctx,
                callables -> {
                    List<Outcome<ToolResponse>> outcomes = executeAll(callables);
                    outcomes.set(1, Outcome.failure(failure));
                    return outcomes;
                });

        ToolCallAction.processToolRequest(parallelRequest(), ctx);

        assertReports(
                ctx,
                List.of("call-1", "call-2", "call-3"),
                List.of("call-1", "call-3"),
                List.of("call-2"));
        verify((ExecutionReporter) ctx)
                .reportExecutionFailedAt(
                        anyString(),
                        anyString(),
                        anyString(),
                        anyMap(),
                        eq(failure),
                        anyString(),
                        anyString());
        ArgumentCaptor<Event> event = ArgumentCaptor.forClass(Event.class);
        verify(ctx).sendEvent(event.capture());
        assertThat(((ToolResponseEvent) event.getValue()).getResponses())
                .extracting(ToolResponse::getCallId, ToolResponse::isSuccess)
                .containsExactly(
                        tuple("call-1", true), tuple("call-2", false), tuple("call-3", true));
    }

    @Test
    void parallelBatchFailureBeforeInvocationRetainsCreatedExecutions() throws Exception {
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        RunnerContext ctx = parallelContext(tool);
        stubParallelExecution(
                ctx,
                callables -> {
                    throw new IllegalStateException("batch failed before invocation");
                });

        ToolCallAction.processToolRequest(parallelRequest(), ctx);

        ArgumentCaptor<Map<String, Object>> metadata = ArgumentCaptor.forClass(Map.class);
        verify((ExecutionReporter) ctx, times(3))
                .reportExecutionCreated(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        metadata.capture());
        assertThat(metadata.getAllValues())
                .extracting(value -> value.get(ToolExecutionMetadataKeys.TOOL_CALL_ID))
                .containsExactlyInAnyOrder("call-1", "call-2", "call-3");
        verify((ExecutionReporter) ctx, never())
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());
        verify((ExecutionReporter) ctx, never())
                .reportExecutionSucceededAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());
        verify((ExecutionReporter) ctx, never())
                .reportExecutionFailedAt(
                        anyString(),
                        anyString(),
                        anyString(),
                        anyMap(),
                        any(Throwable.class),
                        anyString(),
                        anyString());
        verify(tool, never()).call(any());
    }

    @Test
    void timeoutIsReportedAsFailureWithoutRepeatingOnLateCompletion() throws Exception {
        TimeoutException failure = new TimeoutException("request timed out");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        AtomicReference<Future<ToolResponse>> pending = new AtomicReference<>();
        AtomicReference<Instant> reportingStartedAt = new AtomicReference<>();
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any()))
                .thenAnswer(
                        invocation -> {
                            started.countDown();
                            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                            return ToolResponse.text("ok");
                        });
        RunnerContext ctx = parallelContext(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig(true, 1));
        doAnswer(
                        invocation -> {
                            DurableCallable<ToolResponse> callable = invocation.getArgument(0);
                            pending.set(worker.submit(callable::call));
                            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                            throw failure;
                        })
                .when(ctx)
                .durableExecuteAsync(any());
        doAnswer(
                        invocation -> {
                            reportingStartedAt.set(Instant.now());
                            return null;
                        })
                .when((ExecutionReporter) ctx)
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());

        try {
            ToolCallAction.processToolRequest(
                    ChatFixtures.request("test-model", List.of(toolCall("call-1"))), ctx);
            assertReports(ctx, List.of("call-1"), List.of(), List.of("call-1"));
            ArgumentCaptor<String> finishedAt = ArgumentCaptor.forClass(String.class);
            verify((ExecutionReporter) ctx)
                    .reportExecutionFailedAt(
                            anyString(),
                            anyString(),
                            anyString(),
                            anyMap(),
                            eq(failure),
                            anyString(),
                            finishedAt.capture());
            assertThat(Instant.parse(finishedAt.getValue()))
                    .isBeforeOrEqualTo(reportingStartedAt.get());
            assertBusinessResponsesFailed(ctx);
        } finally {
            release.countDown();
            worker.shutdown();
            assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(pending.get().get().isSuccess()).isTrue();
        assertReports(ctx, List.of("call-1"), List.of(), List.of("call-1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void parallelTimeoutTimestampPrecedesResponseProcessingAndReporting(
            boolean completeDuringReporting) throws Exception {
        TimeoutException failure = new TimeoutException("batch timed out");
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        List<Future<ToolResponse>> pending = new ArrayList<>();
        AtomicReference<Instant> responseProcessingStartedAt = new AtomicReference<>();
        ToolResponse firstResponse = mock(ToolResponse.class);
        when(firstResponse.withCall(anyString(), anyString()))
                .thenAnswer(
                        invocation -> {
                            responseProcessingStartedAt.compareAndSet(null, Instant.now());
                            return ToolResponse.text("ok")
                                    .withCall(invocation.getArgument(0), invocation.getArgument(1));
                        });
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any()))
                .thenAnswer(
                        invocation -> {
                            ToolParameters parameters = invocation.getArgument(0);
                            if ("call-1".equals(parameters.getParameter("query"))) {
                                return firstResponse;
                            }
                            started.countDown();
                            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                            return ToolResponse.text("late result");
                        });
        RunnerContext ctx = parallelContext(tool);
        stubParallelExecution(
                ctx,
                callables -> {
                    ToolResponse response = callables.get(0).call();
                    pending.add(workers.submit(callables.get(1)::call));
                    pending.add(workers.submit(callables.get(2)::call));
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    return List.of(
                            Outcome.success(response),
                            Outcome.failure(failure),
                            Outcome.failure(failure));
                });
        doAnswer(
                        invocation -> {
                            if (completeDuringReporting) {
                                release.countDown();
                                for (Future<ToolResponse> future : pending) {
                                    future.get(5, TimeUnit.SECONDS);
                                }
                            }
                            return null;
                        })
                .when((ExecutionReporter) ctx)
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());

        try {
            ToolCallAction.processToolRequest(parallelRequest(), ctx);
            ArgumentCaptor<String> finishedAt = ArgumentCaptor.forClass(String.class);
            verify((ExecutionReporter) ctx, times(2))
                    .reportExecutionFailedAt(
                            anyString(),
                            anyString(),
                            anyString(),
                            anyMap(),
                            eq(failure),
                            anyString(),
                            finishedAt.capture());
            assertThat(finishedAt.getAllValues().get(0))
                    .isEqualTo(finishedAt.getAllValues().get(1));
            assertThat(Instant.parse(finishedAt.getValue()))
                    .isBeforeOrEqualTo(responseProcessingStartedAt.get());
        } finally {
            release.countDown();
            workers.shutdown();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertReports(
                ctx,
                List.of("call-1", "call-2", "call-3"),
                List.of("call-1"),
                List.of("call-2", "call-3"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void parallelTimeoutOmitsStartsAfterResultObservation(boolean startsAfterObservation)
            throws Exception {
        TimeoutException failure = new TimeoutException("batch timed out");
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        Instant observedAt = base.plusSeconds(1);
        Instant delayedStart = startsAfterObservation ? observedAt.plusSeconds(1) : observedAt;
        AtomicReference<Instant> now = new AtomicReference<>(base);
        List<DurableCallable<ToolResponse>> delayed = new ArrayList<>();
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(tool.call(any())).thenReturn(ToolResponse.text("ok"));
        RunnerContext ctx = parallelContext(tool);
        stubParallelExecution(
                ctx,
                callables -> {
                    ToolResponse first = callables.get(0).call();
                    delayed.addAll(callables.subList(1, callables.size()));
                    now.set(observedAt);
                    return List.of(
                            Outcome.success(first),
                            Outcome.failure(failure),
                            Outcome.failure(failure));
                });
        doAnswer(
                        invocation -> {
                            Map<String, Object> metadata = invocation.getArgument(3);
                            if ("call-1"
                                    .equals(metadata.get(ToolExecutionMetadataKeys.TOOL_CALL_ID))) {
                                // The delayed calls enter after the Action has observed the
                                // timeout.
                                now.set(delayedStart);
                                for (DurableCallable<ToolResponse> callable : delayed) {
                                    callable.call();
                                }
                            }
                            return null;
                        })
                .when((ExecutionReporter) ctx)
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());

        try (MockedStatic<Instant> clock = mockStatic(Instant.class)) {
            clock.when(Instant::now).thenAnswer(invocation -> now.get());
            ToolCallAction.processToolRequest(parallelRequest(), ctx);
        }

        assertReports(
                ctx,
                startsAfterObservation ? List.of("call-1") : List.of("call-1", "call-2", "call-3"),
                List.of("call-1"),
                List.of("call-2", "call-3"));
        verify(tool, times(3)).call(any());
        ArgumentCaptor<String> finishedAt = ArgumentCaptor.forClass(String.class);
        verify((ExecutionReporter) ctx, times(2))
                .reportExecutionFailedAt(
                        anyString(),
                        anyString(),
                        anyString(),
                        anyMap(),
                        eq(failure),
                        anyString(),
                        finishedAt.capture());
        assertThat(finishedAt.getAllValues())
                .containsExactly(observedAt.toString(), observedAt.toString());
        ArgumentCaptor<Event> response = ArgumentCaptor.forClass(Event.class);
        verify(ctx).sendEvent(response.capture());
        assertThat(((ToolResponseEvent) response.getValue()).getResponses())
                .extracting(ToolResponse::getCallId, ToolResponse::isSuccess)
                .containsExactly(
                        tuple("call-1", true), tuple("call-2", false), tuple("call-3", false));
    }

    private static void stubParallelExecution(RunnerContext ctx, BatchExecution execution)
            throws Exception {
        List<DurableCallable<ToolResponse>> callables = new ArrayList<>();
        doAnswer(
                        invocation -> {
                            DurableCallable<ToolResponse> callable = invocation.getArgument(0);
                            callables.add(callable);
                            return new TestDurableFuture<>(callable.getId(), callable::call);
                        })
                .when(ctx)
                .durableExecuteAsync(any());
        doAnswer(
                        invocation -> {
                            List<? extends AsyncFuture<ToolResponse>> futures =
                                    invocation.getArgument(0);
                            assertThat(futures).hasSameSizeAs(callables);
                            List<DurableCallable<ToolResponse>> batch = List.copyOf(callables);
                            return new TestDurableFuture<>(
                                    "gather", () -> execution.execute(batch));
                        })
                .when(ctx)
                .gather(any());
    }

    private static List<Outcome<ToolResponse>> executeAll(
            List<DurableCallable<ToolResponse>> callables) {
        List<Outcome<ToolResponse>> outcomes = new ArrayList<>();
        for (DurableCallable<ToolResponse> callable : callables) {
            try {
                outcomes.add(Outcome.success(callable.call()));
            } catch (Exception e) {
                outcomes.add(Outcome.failure(e));
            }
        }
        return outcomes;
    }

    private static RunnerContext parallelContext(Tool tool) throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig(true, 3));
        stubParallelExecution(ctx, ToolCallActionReportTest::executeAll);
        return ctx;
    }

    @FunctionalInterface
    private interface BatchExecution {
        List<Outcome<ToolResponse>> execute(List<DurableCallable<ToolResponse>> callables)
                throws Exception;
    }

    private static ToolRequestEvent parallelRequest() {
        return ChatFixtures.request(
                "test-model", List.of(toolCall("call-1"), toolCall("call-2"), toolCall("call-3")));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void assertReports(
            RunnerContext ctx, List<String> started, List<String> succeeded, List<String> failed)
            throws Exception {
        ExecutionReporter reporter = (ExecutionReporter) ctx;
        Set<String> expectedCreated = new LinkedHashSet<>();
        expectedCreated.addAll(started);
        expectedCreated.addAll(succeeded);
        expectedCreated.addAll(failed);
        ArgumentCaptor<Map> creations = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Map> starts = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Map> successes = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Map> failures = ArgumentCaptor.forClass(Map.class);
        verify(reporter, times(expectedCreated.size()))
                .reportExecutionCreated(anyString(), anyString(), anyString(), creations.capture());
        verify(reporter, times(started.size()))
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), starts.capture(), anyString());
        verify(reporter, times(succeeded.size()))
                .reportExecutionSucceededAt(
                        anyString(), anyString(), anyString(), successes.capture(), anyString());
        verify(reporter, times(failed.size()))
                .reportExecutionFailedAt(
                        anyString(),
                        anyString(),
                        anyString(),
                        failures.capture(),
                        any(Throwable.class),
                        anyString(),
                        anyString());
        assertThat(creations.getAllValues())
                .extracting(m -> m.get(ToolExecutionMetadataKeys.TOOL_CALL_ID))
                .containsExactlyInAnyOrderElementsOf(expectedCreated);
        assertThat(starts.getAllValues())
                .extracting(m -> m.get(ToolExecutionMetadataKeys.TOOL_CALL_ID))
                .containsExactlyInAnyOrderElementsOf(started);
        assertThat(successes.getAllValues())
                .extracting(m -> m.get(ToolExecutionMetadataKeys.TOOL_CALL_ID))
                .containsExactlyInAnyOrderElementsOf(succeeded);
        assertThat(failures.getAllValues())
                .extracting(m -> m.get(ToolExecutionMetadataKeys.TOOL_CALL_ID))
                .containsExactlyInAnyOrderElementsOf(failed);
        assertReportIdentities(reporter);
    }

    private static void assertReportIdentities(ExecutionReporter reporter) {
        Map<String, String> callIds = new LinkedHashMap<>();
        for (Invocation report : mockingDetails(reporter).getInvocations()) {
            if (!report.getMethod().getName().startsWith("reportExecution")) {
                continue;
            }
            String executionId = report.getArgument(0);
            assertThat(executionId).isNotBlank();
            Map<String, Object> metadata = report.getArgument(3);
            String toolCallId = (String) metadata.get(ToolExecutionMetadataKeys.TOOL_CALL_ID);
            String previousId = callIds.putIfAbsent(toolCallId, executionId);
            if (previousId != null) {
                assertThat(executionId).isEqualTo(previousId);
            }
        }
        assertThat(callIds.values()).doesNotHaveDuplicates();
    }

    private static void assertBusinessResponsesFailed(RunnerContext ctx) {
        ArgumentCaptor<Event> event = ArgumentCaptor.forClass(Event.class);
        verify(ctx).sendEvent(event.capture());
        assertThat(((ToolResponseEvent) event.getValue()).getResponses())
                .extracting(ToolResponse::isSuccess)
                .isNotEmpty()
                .containsOnly(false);
    }

    @Test
    void processLoadSkillToolRequestAddsSkillMetadata() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        Tool tool =
                new ReportingTool(
                        ToolType.FUNCTION,
                        Map.of(
                                ToolExecutionMetadataKeys.SKILL_NAME,
                                "math-calculator",
                                ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH,
                                "README.md",
                                ToolExecutionMetadataKeys.SKILL_REGISTERED,
                                true),
                        ToolResponse.text("skill content"));
        when(ctx.getResource("load_skill", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        when(ctx.<ToolResponse>durableExecute(any()))
                .thenAnswer(inv -> inv.<DurableCallable<ToolResponse>>getArgument(0).call());

        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "load_skill");
        function.put("arguments", Map.of("name", "math-calculator", "path", "README.md"));
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("id", "call-1");
        toolCall.put("function", function);
        ToolRequestEvent request = ChatFixtures.request("test-model", List.of(toolCall));

        ToolCallAction.processToolRequest(request, ctx);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ToolExecutionMetadataKeys.TOOL_REQUEST_EVENT_ID, request.getId().toString());
        metadata.put(ToolExecutionMetadataKeys.TOOL_CALL_ID, "call-1");
        metadata.put(ToolExecutionMetadataKeys.TOOL_TYPE, ToolType.FUNCTION.getValue());
        metadata.put(ToolExecutionMetadataKeys.SKILL_NAME, "math-calculator");
        metadata.put(ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH, "README.md");
        metadata.put(ToolExecutionMetadataKeys.SKILL_REGISTERED, true);
        verify((ExecutionReporter) ctx)
                .reportExecutionStartedAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("load_skill"),
                        eq(metadata),
                        anyString());
    }

    @Test
    void durableCacheHitDoesNotRecordToolCallLatency() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        when(ctx.<ToolResponse>durableExecute(any())).thenReturn(ToolResponse.text("cached"));
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "search");
        function.put("arguments", Map.of("query", "flink"));
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("id", "call-1");
        toolCall.put("function", function);

        ToolCallAction.processToolRequest(
                ChatFixtures.request("test-model", List.of(toolCall)), ctx);

        verify(tool, never()).call(any());
        ExecutionReporter reporter = (ExecutionReporter) ctx;
        verify(reporter, never())
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());
        verify(reporter)
                .reportExecutionSucceededAt(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap(),
                        anyString());
    }

    @Test
    void interruptionBeforeToolInvocationReportsCreatedWithoutTerminal() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        when(ctx.<ToolResponse>durableExecute(any()))
                .thenThrow(new InterruptedException("cancelled"));

        Thread.interrupted();
        assertThatThrownBy(
                        () ->
                                ToolCallAction.processToolRequest(
                                        ChatFixtures.request(
                                                "test-model", List.of(toolCall("call-1"))),
                                        ctx))
                .isInstanceOf(InterruptedException.class);
        Thread.interrupted();

        ExecutionReporter reporter = (ExecutionReporter) ctx;
        verify(reporter)
                .reportExecutionCreated(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap());
        verify(reporter, never())
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());
        verifyNoTerminalReport(reporter);
    }

    @Test
    void parallelInterruptionReportsStartedToolsWithoutTerminal() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        Tool tool = mock(Tool.class, CALLS_REAL_METHODS);
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        when(ctx.getConfig()).thenReturn(toolCallConfig(true, 2));
        when(tool.call(any())).thenReturn(ToolResponse.text("ok"));
        stubParallelExecution(
                ctx,
                callables -> {
                    for (DurableCallable<ToolResponse> callable : callables) {
                        callable.call();
                    }
                    throw new InterruptedException("cancelled");
                });

        Thread.interrupted();
        assertThatThrownBy(
                        () ->
                                ToolCallAction.processToolRequest(
                                        ChatFixtures.request(
                                                "test-model",
                                                List.of(toolCall("call-1"), toolCall("call-2"))),
                                        ctx))
                .isInstanceOf(InterruptedException.class);
        Thread.interrupted();

        ExecutionReporter reporter = (ExecutionReporter) ctx;
        verify(reporter, times(2))
                .reportExecutionCreated(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.TOOL),
                        eq("search"),
                        anyMap());
        verify(reporter, times(2))
                .reportExecutionStartedAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());
        verifyNoTerminalReport(reporter);
    }

    @Test
    void executionMetadataCannotMutateToolCallParameters() throws Exception {
        RunnerContext ctx =
                mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
        when(ctx.getResource(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq(ResourceType.CHAT_MODEL)))
                .thenReturn(ChatFixtures.modelWithCallables("search", "missing", "load_skill"));
        List<Event> sentEvents = new ArrayList<>();
        when(ctx.getResource("search", ResourceType.TOOL)).thenReturn(new MutatingMetadataTool());
        when(ctx.getConfig()).thenReturn(toolCallConfig());
        when(ctx.<ToolResponse>durableExecute(any()))
                .thenAnswer(inv -> inv.<DurableCallable<ToolResponse>>getArgument(0).call());
        doAnswer(inv -> sentEvents.add(inv.getArgument(0))).when(ctx).sendEvent(any());

        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "search");
        function.put("arguments", Map.of("query", "flink"));
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("id", "call-1");
        toolCall.put("function", function);

        ToolCallAction.processToolRequest(
                ChatFixtures.request("test-model", List.of(toolCall)), ctx);

        ToolResponseEvent responseEvent = (ToolResponseEvent) sentEvents.get(0);
        assertThat(ChatFixtures.responseFor(responseEvent, "call-1").getText()).isEqualTo("flink");
    }

    private static ReadableConfiguration toolCallConfig() {
        return toolCallConfig(false, 1);
    }

    private static ReadableConfiguration toolCallConfig(boolean async, int parallelism) {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, async);
        config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, parallelism);
        return config;
    }

    private static Map<String, Object> toolCall(String id) {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "search");
        function.put("arguments", Map.of("query", id));
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("id", id);
        toolCall.put("function", function);
        return toolCall;
    }

    private static void verifyNoTerminalReport(ExecutionReporter reporter) throws Exception {
        verify(reporter, never())
                .reportExecutionSucceededAt(
                        anyString(), anyString(), anyString(), anyMap(), anyString());
        verify(reporter, never())
                .reportExecutionFailedAt(
                        anyString(),
                        anyString(),
                        anyString(),
                        anyMap(),
                        any(),
                        anyString(),
                        anyString());
    }

    private static final class ReportingTool extends Tool implements ToolExecutionMetadataProvider {
        private final ToolType toolType;
        private final Map<String, Object> entityMetadata;
        private final ToolResponse response;

        private ReportingTool(
                ToolType toolType, Map<String, Object> entityMetadata, ToolResponse response) {
            super(new ToolMetadata("search", "Search", "{\"type\":\"object\"}"));
            this.toolType = toolType;
            this.entityMetadata = entityMetadata;
            this.response = response;
        }

        @Override
        public ToolType getToolType() {
            return toolType;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return response;
        }

        @Override
        public Map<String, Object> getToolExecutionMetadata(ToolParameters parameters) {
            return entityMetadata;
        }
    }

    private static final class MutatingMetadataTool extends Tool
            implements ToolExecutionMetadataProvider {

        private MutatingMetadataTool() {
            super(new ToolMetadata("search", "Search", "{\"type\":\"object\"}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return ToolResponse.text(parameters.getParameter("query", String.class));
        }

        @Override
        public Map<String, Object> getToolExecutionMetadata(ToolParameters parameters) {
            parameters.addParameter("query", "mutated");
            return Map.of();
        }
    }
}
