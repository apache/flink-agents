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
package org.apache.flink.agents.runtime.operator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.agents.ReActLoopBudget;
import org.apache.flink.agents.api.annotation.ToolParam;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.TokenUsage;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.chat.model.routing.ModelRouter;
import org.apache.flink.agents.api.chat.model.routing.Strategies;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.context.DurableFuture;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.logger.LoggerType;
import org.apache.flink.agents.api.logger.TraceLogOptions;
import org.apache.flink.agents.api.logger.TraceLogTarget;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.subagent.SubagentResult;
import org.apache.flink.agents.api.subagent.SubagentSetup;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolParameterSource;
import org.apache.flink.agents.api.trace.ExecutionReporter;
import org.apache.flink.agents.api.trace.TraceContext;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agents.runtime.actionstate.InMemoryActionStateStore;
import org.apache.flink.agents.runtime.subgraph.SubgraphEvent;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.runtime.tasks.mailbox.TaskMailbox;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledForJreRange(min = JRE.JAVA_21)
@Timeout(20)
public class ChatCallTest {
    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    private static final AtomicInteger TOOL_CALLS = new AtomicInteger();
    private static final List<String> ORDER = new ArrayList<>();
    private static volatile boolean tailStarted;
    private static CountDownLatch tailGate;

    @BeforeEach
    void reset() {
        MODEL_CALLS.set(0);
        TOOL_CALLS.set(0);
        ORDER.clear();
        tailStarted = false;
        tailGate = new CountDownLatch(1);
    }

    public static class Model extends BaseChatModelSetup {
        public Model(ResourceDescriptor descriptor, ResourceContext ctx) {
            super(descriptor, ctx);
        }

        @Override
        public void open() {}

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, Map<String, Object> args, Map<String, Object> params) {
            MODEL_CALLS.incrementAndGet();
            String text = messages.get(0).getText();
            if ("fail".equals(text)) {
                throw new IllegalArgumentException("provider refused");
            }
            if ("fatal".equals(text)) {
                throw new AssertionError("provider fatal");
            }
            if ("tool".equals(text) && messages.size() == 1) {
                return new ChatResult(
                        ChatMessage.assistant(
                                List.of(
                                        new ToolCallBlock(
                                                "tool-1", "echo", Map.of("value", "hello")))),
                        null,
                        null,
                        new TokenUsage(1L, 1L),
                        null,
                        Map.of());
            }
            ORDER.add("model");
            return new ChatResult(ChatMessage.assistant("answer:" + text));
        }
    }

    public static String echo(
            @ToolParam(name = "value") String value,
            @ToolParam(
                            name = "caller",
                            injected = true,
                            source = ToolParameterSource.SHORT_TERM_MEMORY)
                    String caller) {
        assertThat(caller).isEqualTo("visible");
        TOOL_CALLS.incrementAndGet();
        return value;
    }

    public static void caller(Event event, RunnerContext ctx) throws Exception {
        String input = String.valueOf(InputEvent.fromEvent(event).getInput());
        ctx.getShortTermMemory().set("caller", "visible");
        ctx.sendEvent(new Event("ordinary"));
        ctx.chat("model", List.of(ChatMessage.user("unused")));
        DurableFuture<ChatResult> call = ctx.chat("model", List.of(ChatMessage.user(input)));
        try {
            ChatResult response = call.await();
            assertThat(call.await()).isSameAs(response);
            ctx.sendEvent(new OutputEvent(response.getText()));
        } catch (ChatResponseEvent.ChatResponseException error) {
            assertThatThrownBy(call::await)
                    .isInstanceOf(ChatResponseEvent.ChatResponseException.class)
                    .hasMessageContaining("provider refused");
            ctx.sendEvent(new OutputEvent("caught:" + error.getMessage()));
        }
        ORDER.add("caller-finished");
    }

    public static void ordinary(Event event, RunnerContext ctx) {
        ORDER.add("ordinary");
    }

    public static void leaked(Event event, RunnerContext ctx) {
        throw new AssertionError("Private chat event reached user action: " + event.getType());
    }

    public static void recoveryCaller(Event event, RunnerContext ctx) throws Exception {
        ctx.getShortTermMemory().set("caller", "visible");
        if (String.valueOf(InputEvent.fromEvent(event).getInput()).startsWith("budget")) {
            boolean tokens = "budget-tokens".equals(InputEvent.fromEvent(event).getInput());
            var request =
                    new ChatRequestEvent("model", List.of(ChatMessage.user("tool")))
                            .withBudget(
                                    ReActLoopBudget.builder()
                                            .maxTurns(tokens ? 2 : 1)
                                            .maxTokens(tokens ? 2L : null)
                                            .maxTime(Duration.ofMinutes(1))
                                            .mode(ReActLoopBudget.BudgetMode.HARD)
                                            .build());
            try {
                ctx.chat(request).await();
                throw new AssertionError("The restored loop must not start its second turn");
            } catch (ChatResponseEvent.ChatResponseException expected) {
                assertThat(expected)
                        .hasMessageContaining(
                                tokens ? "TOKEN_BUDGET_EXCEEDED" : "TURN_BUDGET_EXCEEDED");
                ctx.sendEvent(new OutputEvent("budget-exhausted"));
                return;
            }
        }
        String prompt = "tool".equals(InputEvent.fromEvent(event).getInput()) ? "tool" : "hello";
        ChatResult response = ctx.chat("model", List.of(ChatMessage.user(prompt))).await();
        ctx.durableExecuteAsync(
                        new DurableCallable<String>() {
                            @Override
                            public String getId() {
                                return "tail";
                            }

                            @Override
                            public Class<String> getResultClass() {
                                return String.class;
                            }

                            @Override
                            public String call() throws Exception {
                                tailStarted = true;
                                tailGate.await();
                                return "done";
                            }
                        })
                .await();
        ctx.sendEvent(new OutputEvent(response.getText()));
    }

    public static void subagentCaller(Event event, RunnerContext ctx) throws Exception {
        SubagentSetup child = (SubagentSetup) ctx.getResource("child", ResourceType.AGENT);
        SubagentResult result = child.submit(ctx, "hello").await();
        ctx.sendEvent(new OutputEvent(((List<?>) result.getResult()).get(0)));
    }

    static AgentPlan plan() throws Exception {
        return plan("caller");
    }

    static AgentPlan plan(String caller) throws Exception {
        Agent agent = new Agent();
        agent.addResource(
                "model",
                ResourceType.CHAT_MODEL,
                ResourceDescriptor.Builder.newBuilder(Model.class.getName())
                        .addInitialArgument("connection", "test")
                        .addInitialArgument("tools", List.of("echo"))
                        .build());
        agent.addResource(
                "echo",
                ResourceType.TOOL,
                Tool.fromMethod(ChatCallTest.class.getMethod("echo", String.class, String.class)));
        agent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                ChatCallTest.class.getMethod(caller, Event.class, RunnerContext.class));
        agent.addAction(
                new String[] {"ordinary"},
                ChatCallTest.class.getMethod("ordinary", Event.class, RunnerContext.class));
        agent.addAction(
                new String[] {
                    ChatRequestEvent.EVENT_TYPE,
                    ChatResponseEvent.EVENT_TYPE,
                    ToolRequestEvent.EVENT_TYPE,
                    ToolResponseEvent.EVENT_TYPE
                },
                ChatCallTest.class.getMethod("leaked", Event.class, RunnerContext.class));
        AgentPlan plan = new AgentPlan(agent);
        // Awaiting a response yields the caller's continuation instead of holding a worker, so both
        // workers stay free for the chat subgraph's asynchronous model/tool work.
        plan.getConfig().set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);
        return plan;
    }

    @Test
    void lazyRepeatedAwaitAndOrdinaryEventIsolation() throws Exception {
        assertThat(run("hello")).containsExactly("answer:hello");
        assertThat(MODEL_CALLS.get()).isEqualTo(1);
        assertThat(ORDER).containsExactly("model", "caller-finished", "ordinary");
    }

    @Test
    void failedChatIsCatchableAndDoesNotFailJob() throws Exception {
        assertThat(run("fail").get(0).toString()).contains("caught:", "provider refused");
        assertThat(ORDER).containsExactly("caller-finished", "ordinary");
    }

    @Test
    void fullChatToolChatLoopWithAsyncModelAndToolExecution(@TempDir Path logDir) throws Exception {
        AgentPlan plan = plan();
        plan.getConfig().set(TraceLogOptions.OUTPUT_TYPE, LoggerType.FILE);
        plan.getConfig().set(TraceLogOptions.BASE_DIR, logDir.toString());
        plan.getConfig().set(TraceLogOptions.TARGETS, List.of(TraceLogTarget.all()));
        assertThat(run(plan, "tool")).containsExactly("answer:tool");
        assertThat(MODEL_CALLS.get()).isEqualTo(2);
        assertThat(TOOL_CALLS.get()).isEqualTo(1);

        Map<String, JsonNode> startedActions = new LinkedHashMap<>();
        List<JsonNode> subgraphEvents = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        try (DirectoryStream<Path> logs = Files.newDirectoryStream(logDir, "traces-*.log")) {
            for (Path log : logs) {
                for (String line : Files.readAllLines(log)) {
                    JsonNode record = mapper.readTree(line);
                    String entityType = record.path("entityType").asText();
                    if (ExecutionReporter.EntityTypes.ACTION.equals(entityType)
                            && TraceRecord.Statuses.STARTED.equals(
                                    record.path("status").asText())) {
                        startedActions.put(record.path("executionId").asText(), record);
                    } else if (TraceContext.EVENT_ENTITY_TYPE.equals(entityType)
                            && SubgraphEvent.EVENT_TYPE.equals(
                                    record.path("entityName").asText())) {
                        subgraphEvents.add(record);
                    }
                }
            }
        }
        assertThat(subgraphEvents).isNotEmpty();
        for (JsonNode event : subgraphEvents) {
            JsonNode metadata = event.path("entityMetadata");
            assertThat(event.hasNonNull("executionId")).isFalse();
            assertThat(metadata.path("eventId").asText()).isNotBlank();
            JsonNode producer = startedActions.get(metadata.path("producerExecutionId").asText());
            assertThat(producer).isNotNull();
            assertThat(event.path("inputRunId").asText())
                    .isEqualTo(producer.path("inputRunId").asText());
            assertThat(metadata.path("upstreamEventId").asText())
                    .isEqualTo(producer.path("entityMetadata").path("triggerEventId").asText());
            assertThat(metadata.path("upstreamActionName").asText())
                    .isEqualTo(producer.path("entityName").asText());
        }
    }

    /**
     * The synchronous invoker branch: with {@code chat.async} and {@code tool-call.async} off, the
     * built-in model and tool actions run through {@code durableExecute} and claim no worker at
     * all, so a single-worker pool carries the whole loop. Awaiting the response does not claim one
     * either — it yields the caller's continuation.
     */
    @Test
    void singleWorkerSupportsSynchronousModelAndToolExecution() throws Exception {
        AgentPlan plan = plan();
        plan.getConfig().set(AgentExecutionOptions.NUM_ASYNC_THREADS, 1);
        plan.getConfig().set(AgentExecutionOptions.CHAT_ASYNC, false);
        plan.getConfig().set(AgentExecutionOptions.TOOL_CALL_ASYNC, false);
        assertThat(run(plan, "tool")).containsExactly("answer:tool");
        assertThat(MODEL_CALLS.get()).isEqualTo(2);
        assertThat(TOOL_CALLS.get()).isEqualTo(1);
        assertThat(ORDER).containsExactly("model", "caller-finished", "ordinary");
    }

    @Test
    void fatalProviderErrorStillFailsTheJob() {
        assertThatThrownBy(() -> run("fatal")).hasRootCauseMessage("provider fatal");
    }

    @Test
    void chatInsideInternalSubagentUsesChildResources() throws Exception {
        Agent child = new Agent();
        child.addResource(
                "model",
                ResourceType.CHAT_MODEL,
                ResourceDescriptor.Builder.newBuilder(Model.class.getName())
                        .addInitialArgument("connection", "test")
                        .build());
        child.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                ChatCallTest.class.getMethod("caller", Event.class, RunnerContext.class));
        Agent parent = new Agent();
        parent.addResource("child", ResourceType.AGENT, child);
        parent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                ChatCallTest.class.getMethod("subagentCaller", Event.class, RunnerContext.class));
        assertThat(run(new AgentPlan(parent), "hello")).containsExactly("answer:hello");
        assertThat(MODEL_CALLS.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"inheritedRouter", "localModel", "localRouter", "inheritedModel"})
    void chatInsideSubagentUsesLocalModelsOrRoutersBeforeInheritedResources(String scenario)
            throws Exception {
        ResourceDescriptor model =
                ResourceDescriptor.Builder.newBuilder(Model.class.getName())
                        .addInitialArgument("connection", "test")
                        .build();
        ResourceDescriptor router =
                ModelRouter.of("candidate").strategy(Strategies.rules(Map.of())).build();
        Agent child = new Agent();
        child.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                ChatCallTest.class.getMethod("caller", Event.class, RunnerContext.class));
        Agent parent = new Agent();
        if ("inheritedModel".equals(scenario)) {
            parent.addResource("model", ResourceType.CHAT_MODEL, model);
        } else if ("localRouter".equals(scenario)) {
            // The router must select candidate, rather than calling the parent's same-name model.
            parent.addResource(
                    "model",
                    ResourceType.CHAT_MODEL,
                    ResourceDescriptor.Builder.newBuilder(UnusableModel.class.getName())
                            .addInitialArgument("connection", "test")
                            .build());
            child.addResource("model", ResourceType.MODEL_ROUTER, router);
            child.addResource("candidate", ResourceType.CHAT_MODEL, model);
        } else {
            parent.addResource("model", ResourceType.MODEL_ROUTER, router);
            if ("localModel".equals(scenario)) {
                // No candidate is registered: mistakenly selecting the hidden parent router fails.
                child.addResource("model", ResourceType.CHAT_MODEL, model);
            } else {
                parent.addResource("candidate", ResourceType.CHAT_MODEL, model);
            }
        }
        parent.addResource("child", ResourceType.AGENT, child);
        parent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                ChatCallTest.class.getMethod("subagentCaller", Event.class, RunnerContext.class));

        assertThat(run(new AgentPlan(parent), "hello")).containsExactly("answer:hello");
        assertThat(MODEL_CALLS.get()).isEqualTo(1);
    }

    /** Must never be constructed when a local router hides this parent model. */
    public static class UnusableModel extends Model {
        public UnusableModel(ResourceDescriptor descriptor, ResourceContext ctx) {
            super(descriptor, ctx);
            throw new IllegalStateException("hidden parent model was constructed");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "0,false", "1,false", "2,false", "3,false", "4,false", "5,false", "6,false", "5,true",
        "6,true"
    })
    void checkpointRecoveryBeforeDispatchAfterResponseAndAfterAwait(int phase, boolean nested)
            throws Exception {
        boolean toolRound = phase >= 3;
        AgentPlan plan = nested ? budgetChildPlan() : plan("recoveryCaller");
        // Deterministically stop between event dispatches; the caller still uses a continuation.
        plan.getConfig().set(AgentExecutionOptions.CHAT_ASYNC, false);
        plan.getConfig().set(AgentExecutionOptions.TOOL_CALL_ASYNC, false);
        InMemoryActionStateStore store = new InMemoryActionStateStore(false);
        OperatorSubtaskState checkpoint;
        InMemoryActionStateStore saved = new InMemoryActionStateStore(false);
        Map<String, List<Long>> checkpointStarts = Map.of();
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> original =
                harness(plan, store)) {
            original.open();
            original.processElement(
                    new StreamRecord<>(
                            phase == 6
                                    ? "budget-tokens"
                                    : phase == 5 ? "budget" : toolRound ? "tool" : "key"));
            original.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
            if (phase >= 1) {
                do {
                    original.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
                } while (nested && MODEL_CALLS.get() == 0);
                assertThat(MODEL_CALLS.get()).isEqualTo(1);
            }
            if (phase == 2) {
                while (!tailStarted) {
                    original.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
                }
            }
            if (phase == 3) {
                while (MODEL_CALLS.get() < 2) {
                    original.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
                }
                assertThat(TOOL_CALLS.get()).isEqualTo(1);
            }
            if (phase >= 4) {
                // Wait for the action journal, not just the provider counter: a nested
                // tool may return on a worker before its completion reaches the mailbox.
                // Snapshot before the second model turn is dispatched.
                while (TOOL_CALLS.get() < 1 || !hasCompletedToolAction(store)) {
                    original.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
                }
                assertThat(TOOL_CALLS.get()).isEqualTo(1);
                assertThat(MODEL_CALLS.get()).isEqualTo(1);
                assertThat(tailStarted).isFalse();
                assertThat(original.getRecordOutput()).isEmpty();
            }
            checkpoint = original.snapshot(1, 1);
            store.getKeyedActionStates()
                    .forEach(
                            (key, states) -> {
                                Map<String, ActionState> copies = new LinkedHashMap<>();
                                states.forEach(
                                        (id, state) ->
                                                copies.put(
                                                        id,
                                                        ActionStateSerde.deserialize(
                                                                ActionStateSerde.serialize(
                                                                        state))));
                                saved.getKeyedActionStates().put(key, copies);
                            });
            if (phase >= 5) checkpointStarts = startTimesByRequest(saved);
        } finally {
            tailGate.countDown();
        }
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> restored =
                harness(plan, saved)) {
            restored.initializeState(checkpoint);
            restored.open();
            ((ActionExecutionOperator<?, ?>) restored.getOperator()).waitInFlightEventsFinished();
            assertThat(MODEL_CALLS.get()).isEqualTo(toolRound && phase < 5 ? 2 : 1);
            assertThat(restored.getRecordOutput()).hasSize(1);
            assertThat(restored.getRecordOutput().iterator().next().getValue())
                    .isEqualTo(
                            phase >= 5
                                    ? "budget-exhausted"
                                    : toolRound ? "answer:tool" : "answer:hello");
            if (phase >= 5) {
                assertThat(checkpointStarts).hasSize(1);
                assertThat(startTimesByRequest(saved)).isEqualTo(checkpointStarts);
            }
            if (toolRound) {
                assertThat(TOOL_CALLS.get()).isEqualTo(1);
            }
        }
    }

    /**
     * The private tool loop of {@code ctx.chat} correlates its tool events with the caller's chat
     * request: every tool request and response names the request that the final response answers.
     */
    @Test
    void ctxChatToolEventsCarryTheCallersRequestId() throws Exception {
        InMemoryActionStateStore store = new InMemoryActionStateStore(false);
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness =
                harness(plan(), store)) {
            harness.open();
            harness.processElement(new StreamRecord<>("tool"));
            ((ActionExecutionOperator<?, ?>) harness.getOperator()).waitInFlightEventsFinished();
            assertThat(harness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly("answer:tool");
        }
        List<Event> events = new ArrayList<>();
        store.getKeyedActionStates().values().stream()
                .flatMap(states -> states.values().stream())
                .forEach(
                        state -> {
                            events.add(state.getTaskEvent());
                            events.addAll(state.getOutputEvents());
                        });
        List<Event> unwrapped = new ArrayList<>();
        for (Event event : events) {
            unwrapped.add(
                    event instanceof SubgraphEvent ? ((SubgraphEvent) event).getDelegate() : event);
        }
        List<ChatResponseEvent> responses =
                unwrapped.stream()
                        .filter(e -> ChatResponseEvent.EVENT_TYPE.equals(e.getType()))
                        .map(ChatResponseEvent::fromEvent)
                        .collect(java.util.stream.Collectors.toList());
        assertThat(responses).hasSize(1);
        java.util.UUID chatRequestId = responses.get(0).getRequestId();
        assertThat(
                        unwrapped.stream()
                                .filter(e -> ToolRequestEvent.EVENT_TYPE.equals(e.getType()))
                                .map(e -> ToolRequestEvent.fromEvent(e).getChatRequestId()))
                .isNotEmpty()
                .containsOnly(chatRequestId);
        assertThat(
                        unwrapped.stream()
                                .filter(e -> ToolResponseEvent.EVENT_TYPE.equals(e.getType()))
                                .map(e -> ToolResponseEvent.fromEvent(e).getChatRequestId()))
                .isNotEmpty()
                .containsOnly(chatRequestId);
    }

    private static boolean hasCompletedToolAction(InMemoryActionStateStore store) {
        return store.getKeyedActionStates().values().stream()
                .flatMap(states -> states.values().stream())
                .anyMatch(
                        state -> {
                            Event event = state.getTaskEvent();
                            if (event instanceof SubgraphEvent)
                                event = ((SubgraphEvent) event).getDelegate();
                            return state.isCompleted()
                                    && ToolRequestEvent.EVENT_TYPE.equals(event.getType());
                        });
    }

    public static void budgetSubagentCaller(Event event, RunnerContext ctx) throws Exception {
        SubagentSetup child = (SubagentSetup) ctx.getResource("child", ResourceType.AGENT);
        SubagentResult result = child.submit(ctx, InputEvent.fromEvent(event).getInput()).await();
        ctx.sendEvent(new OutputEvent(((List<?>) result.getResult()).get(0)));
    }

    private static AgentPlan budgetChildPlan() throws Exception {
        Agent child = new Agent();
        child.addResource(
                "model",
                ResourceType.CHAT_MODEL,
                ResourceDescriptor.Builder.newBuilder(Model.class.getName())
                        .addInitialArgument("connection", "test")
                        .addInitialArgument("tools", List.of("echo"))
                        .build());
        child.addResource(
                "echo",
                ResourceType.TOOL,
                Tool.fromMethod(ChatCallTest.class.getMethod("echo", String.class, String.class)));
        child.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                ChatCallTest.class.getMethod("recoveryCaller", Event.class, RunnerContext.class));
        Agent parent = new Agent();
        parent.addResource("child", ResourceType.AGENT, child);
        parent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                ChatCallTest.class.getMethod(
                        "budgetSubagentCaller", Event.class, RunnerContext.class));
        AgentPlan plan = new AgentPlan(parent);
        plan.getConfig().set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);
        return plan;
    }

    private static Map<String, List<Long>> startTimesByRequest(InMemoryActionStateStore store) {
        Map<String, List<Long>> balances = new LinkedHashMap<>();
        store.getKeyedActionStates().values().stream()
                .flatMap(states -> states.values().stream())
                .flatMap(state -> state.getSensoryMemoryUpdates().stream())
                .filter(update -> update.getPath().endsWith("_LOOP_BUDGET_CONTEXT"))
                .flatMap(update -> ((Map<?, ?>) update.getValue()).entrySet().stream())
                .filter(entry -> ((Map<?, ?>) entry.getValue()).containsKey("started_at_ms"))
                .forEach(
                        entry -> {
                            long start =
                                    ((Number) ((Map<?, ?>) entry.getValue()).get("started_at_ms"))
                                            .longValue();
                            var values =
                                    balances.computeIfAbsent(
                                            entry.getKey().toString(), key -> new ArrayList<>());
                            if (!values.contains(start)) values.add(start);
                        });
        return balances;
    }

    private static KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness(
            AgentPlan plan, InMemoryActionStateStore store) throws Exception {
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new ActionExecutionOperatorFactory<>(plan, true, store),
                (KeySelector<String, String>) value -> value,
                TypeInformation.of(String.class));
    }

    private static List<Object> run(String input) throws Exception {
        return run(plan(), input);
    }

    private static List<Object> run(AgentPlan plan, String input) throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(plan, true),
                        (KeySelector<String, String>) value -> value,
                        TypeInformation.of(String.class))) {
            harness.open();
            harness.processElement(new StreamRecord<>(input));
            ((ActionExecutionOperator<?, ?>) harness.getOperator()).waitInFlightEventsFinished();
            List<Object> values = new ArrayList<>();
            for (Object record : harness.getRecordOutput()) {
                values.add(((StreamRecord<?>) record).getValue());
            }
            return values;
        }
    }
}
