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
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.annotation.ToolParam;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.configuration.ReadableConfiguration;
import org.apache.flink.agents.api.context.AsyncFuture;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.context.DurableFuture;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.MemoryRef;
import org.apache.flink.agents.api.context.Outcome;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.context.TimerMode;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.memory.BaseLongTermMemory;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.subagent.SubagentFuture;
import org.apache.flink.agents.api.subagent.SubagentSetup;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameterInjection;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.ChatFixtures;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.tools.AsyncTool;
import org.apache.flink.agents.plan.tools.FunctionTool;
import org.apache.flink.agents.plan.tools.HookedTool;
import org.apache.flink.agents.plan.tools.ToolCallContext;
import org.apache.flink.agents.plan.utils.ToolResultUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

public class ToolCallActionTest {

    @Test
    void disabledCallDoesNotBlockAllowedCall() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext().withToolCallAsync(false);
        ToolCallAction.processToolRequest(
                ChatFixtures.request(
                        "model",
                        List.of(
                                toolCall("deleteOrder", "denied", "order-1"),
                                toolCall("queryOrder", "allowed", "order-1"))),
                ctx);
        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(response.getResponses())
                .extracting(ToolResponse::getCallId, ToolResponse::isSuccess)
                .containsExactly(tuple("denied", false), tuple("allowed", true));
        assertThat(ctx.durableExecuteIds).containsExactly("tool-call:allowed");
    }

    public static String queryOrder(
            @ToolParam(name = "orderId") String orderId,
            @ToolParam(name = "tenant_id") String tenantId) {
        return tenantId + ":" + orderId;
    }

    static class FailingTool extends Tool {
        FailingTool() {
            super(new ToolMetadata("queryOrder", "Query order.", "{}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            throw new RuntimeException("database timeout");
        }
    }

    static class FakeRunnerContext implements RunnerContext {
        final List<Event> sentEvents = new ArrayList<>();
        private final AgentConfiguration config =
                new AgentConfiguration(
                        Map.of(
                                "tenant_id",
                                "tenant-1",
                                AgentExecutionOptions.TOOL_CALL_ASYNC.getKey(),
                                true));
        private final List<String> durableExecuteIds = new ArrayList<>();
        private final List<String> durableExecuteAsyncIds = new ArrayList<>();
        private final List<List<String>> gatherIds = new ArrayList<>();
        private final AtomicInteger queryOrderCalls = new AtomicInteger();
        private List<Outcome<ToolResponse>> gatherOutcomes;
        private ToolParameterInjection injection = ToolParameterInjection.fromConfig("tenant_id");
        private MemoryObject sensoryMemory;
        private MemoryObject shortTermMemory;

        FakeRunnerContext withInjection(ToolParameterInjection injection) {
            this.injection = injection;
            return this;
        }

        FakeRunnerContext withToolCallAsync(boolean enabled) {
            config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, enabled);
            return this;
        }

        FakeRunnerContext withToolCallParallelism(int parallelism) {
            config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, parallelism);
            return this;
        }

        FakeRunnerContext withGatherOutcomes(List<Outcome<ToolResponse>> outcomes) {
            this.gatherOutcomes = outcomes;
            return this;
        }

        FakeRunnerContext withSensoryMemory(Map<String, Object> values) {
            this.sensoryMemory = new FakeMemoryObject(values);
            return this;
        }

        FakeRunnerContext withShortTermMemory(Map<String, Object> values) {
            this.shortTermMemory = new FakeMemoryObject(values);
            return this;
        }

        @Override
        public void registerTimer(String timerId, Duration delay, Event event, TimerMode mode) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void registerTimerAt(String timerId, Instant deadline, Event event, TimerMode mode) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void registerEventTimeTimer(String timerId, Instant timestamp, Event event) {
            throw new UnsupportedOperationException(
                    "Timers are not supported in this test context");
        }

        @Override
        public void cancelTimer(String timerId) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void sendEvent(Event event) {
            sentEvents.add(event);
        }

        @Override
        public MemoryObject getSensoryMemory() {
            return sensoryMemory;
        }

        @Override
        public DurableFuture<ChatResult> chat(ChatRequestEvent request) {
            throw new UnsupportedOperationException("Chat is not supported by this test context.");
        }

        @Override
        public SubagentFuture submitSubagent(
                SubagentSetup setup, Object prompt, String sessionId, String callId) {
            throw new UnsupportedOperationException(
                    "Sub-agents are not supported by this test context.");
        }

        @Override
        public boolean hasResource(String name, ResourceType type) {
            return false;
        }

        @Override
        public MemoryObject getShortTermMemory() {
            return shortTermMemory;
        }

        @Override
        public BaseLongTermMemory getLongTermMemory() {
            return null;
        }

        @Override
        public FlinkAgentsMetricGroup getAgentMetricGroup() {
            return null;
        }

        @Override
        public FlinkAgentsMetricGroup getActionMetricGroup() {
            return null;
        }

        @Override
        public Resource getResource(String name, ResourceType type) throws Exception {
            if (type == ResourceType.CHAT_MODEL) {
                return ChatFixtures.modelWithCallables("queryOrder");
            }
            assertThat(name).isEqualTo("queryOrder");
            assertThat(type).isEqualTo(ResourceType.TOOL);
            return FunctionTool.fromSerialized(
                    new ToolMetadata("queryOrder", "Query order.", "{}"),
                    new JavaFunction(
                            ToolCallActionTest.class,
                            "queryOrder",
                            new Class[] {String.class, String.class}),
                    Map.of("tenant_id", injection));
        }

        @Override
        public ReadableConfiguration getConfig() {
            return config;
        }

        @Override
        public Map<String, Object> getActionConfig() {
            return Map.of();
        }

        @Override
        public Object getActionConfigValue(String key) {
            return null;
        }

        @Override
        public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
            durableExecuteIds.add(callable.getId());
            return callable.call();
        }

        @Override
        public <T> AsyncFuture<T> executeAsync(java.util.concurrent.Callable<T> callable) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> DurableFuture<T> durableExecuteAsync(DurableCallable<T> callable) {
            durableExecuteAsyncIds.add(callable.getId());
            return new TestDurableFuture<>(callable.getId(), callable::call);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> AsyncFuture<List<Outcome<T>>> gather(List<? extends AsyncFuture<T>> futures) {
            List<String> ids = new ArrayList<>();
            for (AsyncFuture<T> future : futures) {
                ids.add(((TestDurableFuture<T>) future).getId());
            }
            gatherIds.add(ids);
            return new TestDurableFuture<>(
                    "gather",
                    () -> {
                        if (gatherOutcomes != null) {
                            return (List<Outcome<T>>) (List<?>) gatherOutcomes;
                        }
                        List<Outcome<T>> outcomes = new ArrayList<>(futures.size());
                        for (AsyncFuture<T> future : futures) {
                            try {
                                outcomes.add(Outcome.success(future.await()));
                            } catch (Exception e) {
                                outcomes.add(Outcome.failure(e));
                            }
                        }
                        return outcomes;
                    });
        }

        @Override
        public void close() {}
    }

    static class FakeMemoryObject implements MemoryObject {
        private final Map<String, Object> values;
        private final Object value;

        FakeMemoryObject(Map<String, Object> values) {
            this(values, null);
        }

        FakeMemoryObject(Map<String, Object> values, Object value) {
            this.values = values;
            this.value = value;
        }

        @Override
        public MemoryObject get(String path) throws Exception {
            if (!values.containsKey(path)) {
                throw new IllegalArgumentException("Missing path: " + path);
            }
            return new FakeMemoryObject(values, values.get(path));
        }

        @Override
        public MemoryObject get(MemoryRef ref) throws Exception {
            return get(ref.getPath());
        }

        @Override
        public MemoryRef set(String path, Object value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MemoryObject newObject(String path, boolean overwrite) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isExist(String path) {
            return values.containsKey(path);
        }

        @Override
        public List<String> getFieldNames() {
            return new ArrayList<>(values.keySet());
        }

        @Override
        public Map<String, Object> getFields() {
            return Collections.unmodifiableMap(values);
        }

        @Override
        public Object getValue() {
            return value;
        }

        @Override
        public boolean isNestedObject() {
            return value == null;
        }
    }

    @Test
    void processToolRequestOverridesModelSuppliedInjectedParameter() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext();

        Map<String, Object> arguments =
                new HashMap<>(Map.of("orderId", "order-1", "tenant_id", "model-tenant"));
        ToolRequestEvent event =
                ChatFixtures.request(
                        "model",
                        List.of(
                                Map.of(
                                        "id",
                                        "call-1",
                                        "type",
                                        "function",
                                        "function",
                                        Map.of("name", "queryOrder", "arguments", arguments))));

        ToolCallAction.processToolRequest(event, ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isTrue();
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("tenant-1:order-1");
        assertThat(ChatFixtures.responseFor(response, "call-1").getError()).isNull();
        assertThat(arguments)
                .containsOnly(
                        Map.entry("orderId", "order-1"), Map.entry("tenant_id", "model-tenant"));
    }

    @Test
    void processToolRequestInjectsArgsFromSensoryMemory() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext()
                        .withInjection(
                                ToolParameterInjection.fromSensoryMemory("request.tenant_id"))
                        .withSensoryMemory(Map.of("request.tenant_id", "tenant-sensory"));

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("tenant-sensory:order-1");
    }

    @Test
    void processToolRequestInjectsArgsFromShortTermMemory() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext()
                        .withInjection(
                                ToolParameterInjection.fromShortTermMemory("session.tenant_id"))
                        .withShortTermMemory(Map.of("session.tenant_id", "tenant-short"));

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("tenant-short:order-1");
    }

    @Test
    void processToolRequestReportsMissingMemoryPath() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext()
                        .withInjection(
                                ToolParameterInjection.fromSensoryMemory("request.tenant_id"))
                        .withSensoryMemory(Map.of());

        ToolRequestEvent request =
                ChatFixtures.request(
                        "model",
                        List.of(
                                Map.of(
                                        "id",
                                        "call-1",
                                        "type",
                                        "function",
                                        "function",
                                        Map.of(
                                                "name",
                                                "queryOrder",
                                                "arguments",
                                                Map.of(
                                                        "orderId",
                                                        "order-1",
                                                        "tenant_id",
                                                        "model-tenant")))));
        ToolCallAction.processToolRequest(request, ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "call-1").getError())
                .isEqualTo("Missing memory path for injected tool parameter: request.tenant_id");
    }

    @Test
    void processToolRequestReportsNestedMemoryPath() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext()
                        .withInjection(
                                ToolParameterInjection.fromSensoryMemory("request.tenant_id"))
                        .withSensoryMemory(Collections.singletonMap("request.tenant_id", null));

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "call-1").getError())
                .isEqualTo(
                        "Memory path for injected tool parameter must reference a value:"
                                + " request.tenant_id");
    }

    @Test
    void processToolRequestReportsUninitializedMemory() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext()
                        .withInjection(
                                ToolParameterInjection.fromSensoryMemory("request.tenant_id"));

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "call-1").getError())
                .isEqualTo(
                        "Cannot inject tool parameter from sensory_memory because memory is not"
                                + " initialized.");
    }

    @Test
    void processToolRequestEchoesContextOnSuccessAndFailureWithoutInjectingIt() throws Exception {
        Map<String, Object> context = Map.of("task", "lookup", "item_id", "42");
        FakeRunnerContext success = new FakeRunnerContext();
        ToolRequestEvent request = toolRequest("queryOrder", context);
        request.setAttachment("trace", "keep-on-request");

        ToolCallAction.processToolRequest(request, success);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(success.sentEvents.get(0));
        assertThat(response.getUserContext()).isEqualTo(context);
        assertThat(response.getAttributes()).doesNotContainKey("chat_request_id");
        assertThat(response.getRequestId()).isEqualTo(request.getId());
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("tenant-1:order-1");
        assertThat(response.getAttachments()).isEmpty();
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isTrue();

        FakeRunnerContext failed =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        if (type == ResourceType.CHAT_MODEL) {
                            return ChatFixtures.modelWithCallables("queryOrder");
                        }
                        return new FailingTool();
                    }
                };
        ToolRequestEvent failing = toolRequest("queryOrder", context);
        ToolCallAction.processToolRequest(failing, failed);
        ToolResponseEvent failure = ToolResponseEvent.fromEvent(failed.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(failure, "call-1").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(failure, "call-1").getError())
                .isEqualTo("database timeout");
        assertThat(failure.getUserContext()).isEqualTo(context);
        assertThat(failure.getAttributes()).doesNotContainKey("chat_request_id");
        assertThat(failure.getAttachments()).isEmpty();
    }

    @Test
    void processToolRequestOmitsContextWhenTheRequestDoes() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext();
        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);
        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(response.getUserContext()).isNull();
        assertThat(response.getAttributes()).doesNotContainKey("user_context");
    }

    @Test
    void processToolRequestCopiesTheChatRequestIdOnSuccessAndFailure() throws Exception {
        UUID chatRequestId = UUID.randomUUID();
        FakeRunnerContext success = new FakeRunnerContext();
        ToolRequestEvent request = toolRequest("queryOrder").withChatRequestId(chatRequestId);

        ToolCallAction.processToolRequest(request, success);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(success.sentEvents.get(0));
        assertThat(response.getChatRequestId()).isEqualTo(chatRequestId);
        assertThat(response.getRequestId()).isEqualTo(request.getId());
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isTrue();

        FakeRunnerContext failed = new FakeRunnerContext();
        ToolCallAction.processToolRequest(
                toolRequest("deleteOrder").withChatRequestId(chatRequestId), failed);
        ToolResponseEvent failure = ToolResponseEvent.fromEvent(failed.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(failure, "call-1").isSuccess()).isFalse();
        assertThat(failure.getChatRequestId()).isEqualTo(chatRequestId);
    }

    @Test
    void chatRequestsCannotOmitTheModel() {
        ToolRequestEvent request =
                new ToolRequestEvent(toolRequest("queryOrder").getToolCalls())
                        .withChatRequestId(UUID.randomUUID());
        assertThatThrownBy(
                        () -> ToolCallAction.processToolRequest(request, new FakeRunnerContext()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires a model");
    }

    @Test
    void processToolRequestKeepsDiagnosticErrorWhenToolExecutionFails() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        if (type == ResourceType.CHAT_MODEL) {
                            return ChatFixtures.modelWithCallables("queryOrder");
                        }
                        return new FailingTool();
                    }
                };

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("Tool queryOrder execution failed.");
        assertThat(ChatFixtures.responseFor(response, "call-1").getError())
                .isEqualTo("database timeout");
    }

    @Test
    void processToolRequestReturnsErrorForMissingTool() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        if (type == ResourceType.CHAT_MODEL) {
                            return ChatFixtures.modelWithCallables("queryOrder");
                        }
                        throw new RuntimeException("missing resource");
                    }
                };

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("Failed to resolve tool queryOrder.");
        assertThat(ChatFixtures.responseFor(response, "call-1").getError())
                .isEqualTo("missing resource");
    }

    @Test
    void processToolRequestUsesFallbackWhenMissingToolErrorHasNoMessage() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        if (type == ResourceType.CHAT_MODEL) {
                            return ChatFixtures.modelWithCallables("queryOrder");
                        }
                        throw new RuntimeException();
                    }
                };

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").getError())
                .isEqualTo("Tool does not exist.");
    }

    @Test
    void processToolRequestUsesParallelBatchForMultipleTools() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext();

        ToolCallAction.processToolRequest(toolRequest("queryOrder", "call-1", "call-2"), ctx);

        assertThat(ctx.gatherIds).containsExactly(List.of("tool-call:call-1", "tool-call:call-2"));
        assertThat(ctx.durableExecuteAsyncIds)
                .containsExactly("tool-call:call-1", "tool-call:call-2");
        assertThat(ctx.durableExecuteIds).isEmpty();
        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("tenant-1:order-1");
        assertThat(ChatFixtures.responseFor(response, "call-2").getText())
                .isEqualTo("tenant-1:order-2");
    }

    /** An async-capable tool with an ordinary name: dispatch must not depend on subagent names. */
    private static class AsyncEchoTool extends Tool implements AsyncTool {
        AsyncEchoTool() {
            super(new ToolMetadata("queryOrder", "Echo asynchronously.", "{}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            throw new AssertionError("AsyncTool must be called through callAsync.");
        }

        @Override
        public AsyncFuture<ToolResponse> callAsync(
                RunnerContext ctx, ToolParameters parameters, ToolCallContext callContext) {
            return new TestDurableFuture<>(
                    "async:" + callContext.getCallId(), () -> ToolResponse.text("async-result"));
        }
    }

    @Test
    void processToolRequestMixesAsyncCapabilityWithOrdinaryToolWithoutExtraDurableCall()
            throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    private int lookups;

                    @Override
                    public Resource getResource(String name, ResourceType type) throws Exception {
                        return type == ResourceType.TOOL && lookups++ == 0
                                ? new AsyncEchoTool()
                                : super.getResource(name, type);
                    }
                }.withToolCallParallelism(2);

        ToolCallAction.processToolRequest(toolRequest("queryOrder", "call-1", "call-2"), ctx);

        assertThat(ctx.gatherIds).containsExactly(List.of("async:call-1", "tool-call:call-2"));
        assertThat(ctx.durableExecuteAsyncIds).containsExactly("tool-call:call-2");
        assertThat(ctx.durableExecuteIds).isEmpty();
        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("async-result");
        assertThat(ChatFixtures.responseFor(response, "call-2").getText())
                .isEqualTo("tenant-1:order-2");
    }

    @Test
    void processToolRequestAwaitsAsyncCapabilityEvenWhenAsyncConfigIsDisabled() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) throws Exception {
                        return type == ResourceType.TOOL
                                ? new AsyncEchoTool()
                                : super.getResource(name, type);
                    }
                }.withToolCallAsync(false);

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        assertThat(ctx.durableExecuteIds).isEmpty();
        assertThat(ctx.durableExecuteAsyncIds).isEmpty();
        assertThat(ctx.gatherIds).isEmpty();
        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("async-result");
    }

    @Test
    void processToolRequestUsesSerialAsyncWhenParallelismIsOne() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext().withToolCallParallelism(1);

        ToolCallAction.processToolRequest(toolRequest("queryOrder", "call-1", "call-2"), ctx);

        assertThat(ctx.gatherIds).isEmpty();
        assertThat(ctx.durableExecuteAsyncIds)
                .containsExactly("tool-call:call-1", "tool-call:call-2");
        assertThat(ctx.durableExecuteIds).isEmpty();
    }

    @Test
    void processToolRequestUsesSyncWhenAsyncDisabled() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext().withToolCallAsync(false);

        ToolCallAction.processToolRequest(toolRequest("queryOrder", "call-1", "call-2"), ctx);

        assertThat(ctx.gatherIds).isEmpty();
        assertThat(ctx.durableExecuteAsyncIds).isEmpty();
        assertThat(ctx.durableExecuteIds).containsExactly("tool-call:call-1", "tool-call:call-2");
    }

    @Test
    void processToolRequestDoesNotBatchSingleTool() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext();

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        assertThat(ctx.gatherIds).isEmpty();
        assertThat(ctx.durableExecuteAsyncIds).containsExactly("tool-call:call-1");
        assertThat(ctx.durableExecuteIds).isEmpty();
    }

    @Test
    void processToolRequestExcludesMissingToolFromParallelBatch() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) throws Exception {
                        if (type == ResourceType.CHAT_MODEL) {
                            return ChatFixtures.modelWithCallables("queryOrder", "missingTool");
                        }
                        if ("missingTool".equals(name)) {
                            throw new RuntimeException("missing resource");
                        }
                        return super.getResource(name, type);
                    }
                };

        ToolCallAction.processToolRequest(
                ChatFixtures.request(
                        "model",
                        List.of(
                                toolCall("missingTool", "missing-call", "order-0"),
                                toolCall("queryOrder", "call-1", "order-1"),
                                toolCall("queryOrder", "call-2", "order-2"))),
                ctx);

        assertThat(ctx.gatherIds).containsExactly(List.of("tool-call:call-1", "tool-call:call-2"));
        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "missing-call").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "missing-call").getError())
                .isEqualTo("missing resource");
    }

    @Test
    void processToolRequestRecordsOutcomeFailureAsToolError() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext()
                        .withGatherOutcomes(
                                List.of(
                                        Outcome.success(ToolResponse.text("ok")),
                                        Outcome.failure(new RuntimeException("boom"))));

        ToolCallAction.processToolRequest(toolRequest("queryOrder", "call-1", "call-2"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isTrue();
        assertThat(ChatFixtures.responseFor(response, "call-1").getText()).isEqualTo("ok");
        assertThat(ChatFixtures.responseFor(response, "call-2").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "call-2").getText())
                .isEqualTo("Tool queryOrder execution failed.");
        assertThat(ChatFixtures.responseFor(response, "call-2").getError()).isEqualTo("boom");
    }

    @Test
    void processToolRequestRecordsInfrastructureFailureForAllParallelTools() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public <T> AsyncFuture<List<Outcome<T>>> gather(
                            List<? extends AsyncFuture<T>> futures) {
                        return new TestDurableFuture<>(
                                "gather",
                                () -> {
                                    throw new IllegalStateException("persist failed");
                                });
                    }
                };

        ToolCallAction.processToolRequest(toolRequest("queryOrder", "call-1", "call-2"), ctx);

        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "call-2").isSuccess()).isFalse();
        assertThat(ChatFixtures.responseFor(response, "call-1").getError())
                .isEqualTo("persist failed");
        assertThat(ChatFixtures.responseFor(response, "call-2").getError())
                .isEqualTo("persist failed");
    }

    @Test
    void processToolRequestPropagatesWrappedCancellationWithoutSendingResponse() throws Exception {
        for (boolean parallel : List.of(false, true)) {
            for (Exception failure :
                    List.of(
                            new RuntimeException(new InterruptedException()),
                            new java.nio.channels.ClosedByInterruptException(),
                            new java.util.concurrent.CancellationException())) {
                FakeRunnerContext ctx =
                        new FakeRunnerContext() {
                            @Override
                            public <T> T durableExecute(DurableCallable<T> callable)
                                    throws Exception {
                                throw failure;
                            }

                            @Override
                            public <T> AsyncFuture<List<Outcome<T>>> gather(
                                    List<? extends AsyncFuture<T>> futures) {
                                return new TestDurableFuture<>(
                                        "gather",
                                        () -> {
                                            throw failure;
                                        });
                            }
                        }.withToolCallAsync(parallel);
                try {
                    assertThatThrownBy(
                                    () ->
                                            ToolCallAction.processToolRequest(
                                                    toolRequest("queryOrder", "call-1", "call-2"),
                                                    ctx))
                            .isSameAs(failure);
                    assertThat(ctx.sentEvents).isEmpty();
                    assertThat(Thread.interrupted())
                            .isEqualTo(
                                    !(failure
                                            instanceof java.util.concurrent.CancellationException));
                } finally {
                    Thread.interrupted();
                }
            }
        }
    }

    @Test
    void processToolRequestPropagatesInterruptionInsteadOfRecordingToolError() {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
                        throw new InterruptedException("cancelled");
                    }
                }.withToolCallAsync(false);

        Thread.interrupted();

        assertThatExceptionOfType(InterruptedException.class)
                .isThrownBy(
                        () -> ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx));

        assertThat(Thread.interrupted()).as("interrupt status should be restored").isTrue();
        // No ToolResponseEvent should go out for a cancelled call: the loop must not fold the
        // interruption into a tool-error response and drive a further chat call off it.
        assertThat(ctx.sentEvents).isEmpty();
    }

    @Test
    void processToolRequestStopsSequentialLoopOnFirstInterruptionWithoutRunningLaterTools() {
        AtomicInteger calls = new AtomicInteger();
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
                        if (calls.incrementAndGet() == 1) {
                            throw new InterruptedException("cancelled");
                        }
                        return callable.call();
                    }
                }.withToolCallAsync(false);

        Thread.interrupted();

        assertThatExceptionOfType(InterruptedException.class)
                .isThrownBy(
                        () ->
                                ToolCallAction.processToolRequest(
                                        toolRequest("queryOrder", "call-1", "call-2"), ctx));

        Thread.interrupted();
        assertThat(calls.get())
                .as("the second tool call must not run once the first is interrupted")
                .isEqualTo(1);
        assertThat(ctx.sentEvents).isEmpty();
    }

    @Test
    void processToolRequestPropagatesInterruptionFromParallelBatchWithoutRecordingToolErrors() {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public <T> AsyncFuture<List<Outcome<T>>> gather(
                            List<? extends AsyncFuture<T>> futures) {
                        return new TestDurableFuture<>(
                                "gather",
                                () -> {
                                    throw new InterruptedException("cancelled");
                                });
                    }
                };

        Thread.interrupted();

        assertThatExceptionOfType(InterruptedException.class)
                .isThrownBy(
                        () ->
                                ToolCallAction.processToolRequest(
                                        toolRequest("queryOrder", "call-1", "call-2"), ctx));

        assertThat(Thread.interrupted()).as("interrupt status should be restored").isTrue();
        assertThat(ctx.sentEvents).isEmpty();
    }

    /**
     * Follow-up (review: consumers cast the concrete event instead of calling {@code fromEvent}): a
     * built-in {@link ToolRequestEvent} crossing the JSON boundary is restored to its concrete
     * subclass by {@link Event#fromJson}, so the bare cast in {@link
     * ToolCallAction#processToolRequest} succeeds. Were restoration to degrade to a generic {@link
     * Event}, both the instanceof assertion and the cast would fail.
     */
    @Test
    void restoredToolRequestReachesActionAsConcreteType() throws Exception {
        String wireJson = new ObjectMapper().writeValueAsString(toolRequest("queryOrder"));

        Event restored = Event.fromJson(wireJson);

        assertThat(restored).isInstanceOf(ToolRequestEvent.class);
        FakeRunnerContext ctx = new FakeRunnerContext();
        ToolCallAction.processToolRequest(restored, ctx);
        ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isTrue();
        assertThat(ChatFixtures.responseFor(response, "call-1").getText())
                .isEqualTo("tenant-1:order-1");
    }

    /** Returns a response that already carries another call's identity. */
    static class StampedTool extends Tool {
        StampedTool() {
            super(new ToolMetadata("stamped", "Stamped.", "{}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return ToolResponse.text("stamped").withCall("other-id", "other-tool");
        }
    }

    static class NullTool extends Tool {
        NullTool() {
            super(new ToolMetadata("nullTool", "Null.", "{}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return null;
        }
    }

    public static String explode(@ToolParam(name = "orderId") String orderId) {
        throw new IllegalStateException("db down: secret-reason");
    }

    /** Resolves one tool per name, remembers what the durable boundary stored. */
    static class MixedContext extends FakeRunnerContext {
        final List<ToolResponse> stored = new ArrayList<>();

        @Override
        public Resource getResource(String name, ResourceType type) throws Exception {
            if (type == ResourceType.CHAT_MODEL) {
                return ChatFixtures.modelWithCallables(
                        "queryOrder", "absent", "failing", "stamped", "nullTool");
            }
            switch (name) {
                case "absent":
                    throw new RuntimeException("missing resource");
                case "failing":
                    return new FailingTool();
                case "stamped":
                    return new StampedTool();
                case "nullTool":
                    return new NullTool();
                default:
                    return super.getResource(name, type);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
            T value = super.durableExecute(callable);
            stored.add((ToolResponse) value);
            return value;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> DurableFuture<T> durableExecuteAsync(DurableCallable<T> callable) {
            return new TestDurableFuture<>(
                    callable.getId(),
                    () -> {
                        T value = callable.call();
                        stored.add((ToolResponse) value);
                        return value;
                    });
        }
    }

    private static MixedContext mixedContext(String mode) {
        MixedContext ctx = new MixedContext();
        switch (mode) {
            case "sync":
                return (MixedContext) ctx.withToolCallAsync(false);
            case "serial":
                return (MixedContext) ctx.withToolCallParallelism(1);
            default:
                return (MixedContext) ctx.withToolCallParallelism(4);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sync", "serial", "parallel"})
    void aMixedBatchAnswersEveryCallAtItsOwnPositionWithTheRequestsIdentity(String mode)
            throws Exception {
        MixedContext ctx = mixedContext(mode);

        ToolCallAction.processToolRequest(
                ChatFixtures.request(
                        "model",
                        List.of(
                                toolCall("queryOrder", "c-ok1", "order-1"),
                                toolCall("absent", "c-missing", "order-2"),
                                toolCall("failing", "c-throws", "order-3"),
                                toolCall("stamped", "c-stamped", "order-4"),
                                toolCall("nullTool", "c-null", "order-5"),
                                toolCall("queryOrder", "c-ok2", "order-6"))),
                ctx);

        ToolResponseEvent event = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(event.getResponses())
                .extracting(
                        ToolResponse::getCallId, ToolResponse::getToolName, ToolResponse::isSuccess)
                .containsExactly(
                        tuple("c-ok1", "queryOrder", true),
                        tuple("c-missing", "absent", false),
                        tuple("c-throws", "failing", false),
                        tuple("c-stamped", "stamped", true),
                        tuple("c-null", "nullTool", false),
                        tuple("c-ok2", "queryOrder", true));
        assertThat(event.getResponses())
                .extracting(ToolResponse::getText)
                .containsExactly(
                        "tenant-1:order-1",
                        "Failed to resolve tool absent.",
                        "Tool failing execution failed.",
                        "stamped",
                        "Tool nullTool execution failed.",
                        "tenant-1:order-6");
        assertThat(event.getResponses())
                .extracting(ToolResponse::getError)
                .containsExactly(
                        null,
                        "missing resource",
                        "database timeout",
                        null,
                        ToolResultUtils.NULL_RESPONSE_MESSAGE,
                        null);
        // The identity is added after the durable boundary, so what a tool stores never gets it.
        assertThat(ctx.stored)
                .filteredOn(response -> response != null && !response.getText().equals("stamped"))
                .isNotEmpty()
                .allSatisfy(
                        response -> {
                            assertThat(response.getCallId()).isNull();
                            assertThat(response.getToolName()).isNull();
                        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"sync", "serial", "parallel"})
    void aReplayedStoredResultWithoutIdentityIsIdentifiedAgainWithoutRunningTheTool(String mode)
            throws Exception {
        ToolResponse stored = ToolResponse.text("stored");
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    @SuppressWarnings("unchecked")
                    public <T> T durableExecute(DurableCallable<T> callable) {
                        return (T) stored;
                    }

                    @Override
                    @SuppressWarnings("unchecked")
                    public <T> DurableFuture<T> durableExecuteAsync(DurableCallable<T> callable) {
                        return new TestDurableFuture<>(callable.getId(), () -> (T) stored);
                    }
                };
        if (mode.equals("sync")) {
            ctx.withToolCallAsync(false);
        } else {
            ctx.withToolCallParallelism(mode.equals("serial") ? 1 : 4);
        }

        ToolCallAction.processToolRequest(toolRequest("queryOrder", "call-1", "call-2"), ctx);

        ToolResponseEvent event = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(event.getResponses())
                .extracting(
                        ToolResponse::getCallId, ToolResponse::getToolName, ToolResponse::getText)
                .containsExactly(
                        tuple("call-1", "queryOrder", "stored"),
                        tuple("call-2", "queryOrder", "stored"));
        assertThat(stored.getCallId()).isNull();
        assertThat(stored.getToolName()).isNull();
    }

    private static FakeRunnerContext explodingToolContext(boolean withPostHook) {
        return new FakeRunnerContext() {
            @Override
            public Resource getResource(String name, ResourceType type) throws Exception {
                if (type == ResourceType.CHAT_MODEL) {
                    return ChatFixtures.modelWithCallables("explode");
                }
                Tool tool =
                        FunctionTool.fromSerialized(
                                new ToolMetadata("explode", "Explode.", "{}"),
                                new JavaFunction(
                                        ToolCallActionTest.class,
                                        "explode",
                                        new Class[] {String.class}),
                                Map.of());
                return withPostHook ? new HookedTool(tool, List.of(), List.of(ctx -> ctx)) : tool;
            }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFunctionToolExceptionShowsTheModelOnlyThatTheCallFailed(boolean withPostHook)
            throws Exception {
        FakeRunnerContext ctx = explodingToolContext(withPostHook);

        ToolCallAction.processToolRequest(
                ChatFixtures.request("model", List.of(toolCall("explode", "call-1", "order-1"))),
                ctx);

        ToolResponse response =
                ToolResponseEvent.fromEvent(ctx.sentEvents.get(0)).getResponses().get(0);
        assertThat(response.isError()).isTrue();
        assertThat(response.getText()).isEqualTo("Tool explode execution failed.");
        assertThat(response.getError()).isEqualTo("db down: secret-reason");
    }

    @Test
    void aHookRejectionShowsTheModelOnlyThatTheCallFailed() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) throws Exception {
                        if (type == ResourceType.CHAT_MODEL) {
                            return ChatFixtures.modelWithCallables("queryOrder");
                        }
                        return new HookedTool(
                                new FailingTool(),
                                List.of(c -> c.rejectToolCall("policy: no deletes")),
                                List.of());
                    }
                };

        ToolCallAction.processToolRequest(toolRequest("queryOrder"), ctx);

        ToolResponse response =
                ToolResponseEvent.fromEvent(ctx.sentEvents.get(0)).getResponses().get(0);
        assertThat(response.getText()).isEqualTo("Tool queryOrder execution failed.");
        assertThat(response.getError()).contains("policy: no deletes");
    }

    @Test
    void aPostHookThatClearsTheBlocksOfAFailedResponseFailsOnlyThatCall() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) throws Exception {
                        if (type == ResourceType.CHAT_MODEL) {
                            return ChatFixtures.modelWithCallables("queryOrder", "failing");
                        }
                        if (name.equals("failing")) {
                            return new HookedTool(
                                    new FailingToolReturningError(),
                                    List.of(),
                                    List.of(
                                            c -> {
                                                c.setResult(c.getResult().withBlocks(List.of()));
                                                return c;
                                            }));
                        }
                        return super.getResource(name, type);
                    }
                }.withToolCallParallelism(4);

        ToolCallAction.processToolRequest(
                ChatFixtures.request(
                        "model",
                        List.of(
                                toolCall("failing", "c-bad", "order-1"),
                                toolCall("queryOrder", "c-ok", "order-2"))),
                ctx);

        ToolResponseEvent event = ToolResponseEvent.fromEvent(ctx.sentEvents.get(0));
        assertThat(event.getResponses())
                .extracting(ToolResponse::getCallId, ToolResponse::isSuccess)
                .containsExactly(tuple("c-bad", false), tuple("c-ok", true));
        assertThat(event.getResponses().get(0).getText())
                .isEqualTo("Tool failing execution failed.");
        assertThat(event.getResponses().get(0).getError()).contains("Hook failed for tool");
    }

    @Test
    void aNullResultFromAToolWithPostHooksIsReportedAsNull() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) throws Exception {
                        if (type == ResourceType.CHAT_MODEL) {
                            return ChatFixtures.modelWithCallables("nullTool");
                        }
                        return new HookedTool(new NullTool(), List.of(), List.of(c -> c));
                    }
                };

        ToolCallAction.processToolRequest(
                ChatFixtures.request("model", List.of(toolCall("nullTool", "call-1", "order-1"))),
                ctx);

        ToolResponse response =
                ToolResponseEvent.fromEvent(ctx.sentEvents.get(0)).getResponses().get(0);
        assertThat(response.getText()).isEqualTo("Tool nullTool execution failed.");
        assertThat(response.getError()).isEqualTo(ToolResultUtils.NULL_RESPONSE_MESSAGE);
    }

    /** Returns a failed response, as a tool reporting its own failure does. */
    static class FailingToolReturningError extends Tool {
        FailingToolReturningError() {
            super(new ToolMetadata("failing", "Fails.", "{}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return ToolResponse.error("tool says no");
        }
    }

    private static ToolRequestEvent toolRequest(String toolName) {
        return ChatFixtures.request("model", List.of(toolCall(toolName, "call-1", "order-1")));
    }

    private static ToolRequestEvent toolRequest(String toolName, Map<String, Object> userContext) {
        ToolRequestEvent base = toolRequest(toolName);
        return new ToolRequestEvent(base.getModel(), base.getToolCalls())
                .withUserContext(userContext);
    }

    private static ToolRequestEvent toolRequest(String toolName, String... ids) {
        List<Map<String, Object>> toolCalls = new ArrayList<>();
        for (int i = 0; i < ids.length; i++) {
            toolCalls.add(toolCall(toolName, ids[i], "order-" + (i + 1)));
        }
        return ChatFixtures.request("model", toolCalls);
    }

    private static Map<String, Object> toolCall(String toolName, String id, String orderId) {
        return Map.of(
                "id",
                id,
                "type",
                "function",
                "function",
                Map.of("name", toolName, "arguments", Map.of("orderId", orderId)));
    }
}
