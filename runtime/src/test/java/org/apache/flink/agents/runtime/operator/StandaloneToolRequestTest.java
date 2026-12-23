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

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.ToolParam;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.plan.actions.ToolCallAction;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tool requests that an application sends without a chat (issue #1694), through the real operator,
 * the real action matcher and every built-in action. The application's own handlers run next to the
 * built-in chat action, as they do in a job.
 */
@Timeout(30)
public class StandaloneToolRequestTest {
    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    private static final List<String> MODEL_INPUTS = new CopyOnWriteArrayList<>();
    private static final List<ToolResponseEvent> RESPONSES = new CopyOnWriteArrayList<>();
    private static volatile UUID chatRequestId;
    private static volatile UUID foreignToolRequestId;
    private static volatile UUID foreignChatRequestId;

    @BeforeEach
    void reset() {
        MODEL_CALLS.set(0);
        MODEL_INPUTS.clear();
        RESPONSES.clear();
        chatRequestId = null;
        foreignToolRequestId = null;
        foreignChatRequestId = null;
    }

    /** Asks for the echo tool once for the prompt "tool", then answers from the conversation. */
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
            MODEL_INPUTS.add(
                    messages.stream()
                            .flatMap(message -> message.getBlocks().stream())
                            .filter(ToolResultBlock.class::isInstance)
                            .map(block -> ((ToolResultBlock) block).getText())
                            .collect(Collectors.joining("|")));
            if (messages.size() == 1 && "tool".equals(messages.get(0).getText())) {
                return new ChatResult(
                        ChatMessage.assistant(
                                List.of(
                                        new ToolCallBlock(
                                                "chat-call", "echo", Map.of("value", "chat")))));
            }
            return new ChatResult(ChatMessage.assistant("answer:" + messages.get(0).getText()));
        }
    }

    public static String echo(@ToolParam(name = "value") String value) {
        return "echo:" + value;
    }

    public static String join(@ToolParam(name = "items") List<String> items) {
        return "joined:" + String.join(",", items);
    }

    public static String boom(@ToolParam(name = "value") String value) {
        throw new IllegalStateException("boom failed");
    }

    private static ToolRequestEvent direct(String call, String tool, Map<String, Object> input) {
        return new ToolRequestEvent("model", List.of(new ToolCallBlock(call, tool, input)))
                .withUserContext(Map.of("who", "app"));
    }

    public static void caller(Event event, RunnerContext ctx) throws Exception {
        switch (String.valueOf(InputEvent.fromEvent(event).getInput())) {
            case "direct":
                ctx.sendEvent(direct("d1", "echo", Map.of("value", "direct")));
                break;
            case "failing":
                ctx.sendEvent(direct("d1", "boom", Map.of("value", "direct")));
                break;
            case "mixed":
                ChatRequestEvent request =
                        new ChatRequestEvent("model", List.of(ChatMessage.user("tool")));
                chatRequestId = request.getId();
                ctx.sendEvent(request);
                ctx.sendEvent(direct("d1", "echo", Map.of("value", "direct")));
                break;
            case "chat":
            case "lost-conversation":
                ChatRequestEvent only =
                        new ChatRequestEvent("model", List.of(ChatMessage.user("tool")));
                chatRequestId = only.getId();
                ctx.sendEvent(only);
                break;
            case "immutable":
                Map<String, Object> input = new HashMap<>();
                input.put("items", Collections.unmodifiableList(List.of("a", "b")));
                Map<String, Object> metadata = new HashMap<>();
                metadata.put("tags", Collections.unmodifiableList(List.of("t")));
                metadata.put("nested", Collections.unmodifiableMap(Map.of("k", List.of("v"))));
                ctx.sendEvent(
                        new ToolRequestEvent(
                                        "model",
                                        Collections.unmodifiableList(
                                                List.of(
                                                        new ToolCallBlock(
                                                                "d1",
                                                                "join",
                                                                Collections.unmodifiableMap(input),
                                                                Collections.unmodifiableMap(
                                                                        metadata)))))
                                .withUserContext(Map.of("who", "app")));
                break;
            case "foreign":
                foreignToolRequestId = UUID.randomUUID();
                foreignChatRequestId = UUID.randomUUID();
                ctx.sendEvent(
                        new ToolResponseEvent(
                                        foreignToolRequestId,
                                        Map.of(
                                                "c",
                                                org.apache.flink.agents.api.tools.ToolResponse.text(
                                                        "x")),
                                        Map.of("c", true),
                                        Map.of())
                                .withChatRequestId(foreignChatRequestId));
                break;
            default:
                throw new IllegalArgumentException("unknown input");
        }
    }

    /** Runs next to the built-in chat action; it sees every response, direct or from a chat. */
    public static void onToolResponse(Event event, RunnerContext ctx) throws Exception {
        ToolResponseEvent response = ToolResponseEvent.fromEvent(event);
        RESPONSES.add(response);
        String source = response.getChatRequestId() == null ? "direct" : "chat";
        String text =
                response.getResponses().values().iterator().next().isSuccess()
                        ? response.getResponses().values().iterator().next().getText()
                        : "failed:" + response.getError().values().iterator().next();
        ctx.sendEvent(new OutputEvent(source + ":" + text));
    }

    public static void onChatResponse(Event event, RunnerContext ctx) {
        ctx.sendEvent(
                new OutputEvent(
                        "chat-answer:"
                                + ChatResponseEvent.fromEvent(event).getResponse().getText()));
    }

    /** A sibling action could clear the conversation after the tool response was processed. */
    public static void loseConversationThenCallTool(Event event, RunnerContext ctx)
            throws Exception {
        ctx.getSensoryMemory().set("_TOOL_CALL_CONTEXT", new HashMap<UUID, Object>());
        ToolCallAction.processToolRequest(event, ctx);
    }

    private static AgentPlan plan(boolean loseConversation) throws Exception {
        Agent agent = new Agent();
        agent.addResource(
                "model",
                ResourceType.CHAT_MODEL,
                ResourceDescriptor.Builder.newBuilder(Model.class.getName())
                        .addInitialArgument("connection", "test")
                        .addInitialArgument("tools", List.of("echo", "boom", "join"))
                        .build());
        agent.addResource(
                "echo",
                ResourceType.TOOL,
                Tool.fromMethod(StandaloneToolRequestTest.class.getMethod("echo", String.class)));
        agent.addResource(
                "join",
                ResourceType.TOOL,
                Tool.fromMethod(StandaloneToolRequestTest.class.getMethod("join", List.class)));
        agent.addResource(
                "boom",
                ResourceType.TOOL,
                Tool.fromMethod(StandaloneToolRequestTest.class.getMethod("boom", String.class)));
        agent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                StandaloneToolRequestTest.class.getMethod(
                        "caller", Event.class, RunnerContext.class));
        agent.addAction(
                new String[] {ToolResponseEvent.EVENT_TYPE},
                StandaloneToolRequestTest.class.getMethod(
                        "onToolResponse", Event.class, RunnerContext.class));
        agent.addAction(
                new String[] {ChatResponseEvent.EVENT_TYPE},
                StandaloneToolRequestTest.class.getMethod(
                        "onChatResponse", Event.class, RunnerContext.class));
        if (loseConversation) {
            agent.addAction(
                    new String[] {ToolRequestEvent.EVENT_TYPE},
                    StandaloneToolRequestTest.class.getMethod(
                            "loseConversationThenCallTool", Event.class, RunnerContext.class));
        }
        AgentPlan compiled = new AgentPlan(agent);
        if (!loseConversation) {
            return compiled;
        }
        Map<String, Action> actions = new LinkedHashMap<>(compiled.getActions());
        actions.remove("tool_call_action");
        return new AgentPlan(actions, compiled.getResourceProviders(), compiled.getConfig());
    }

    private static List<Object> run(String input, boolean rocksDb, boolean loseConversation)
            throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(plan(loseConversation), true),
                        (KeySelector<String, String>) value -> "key",
                        TypeInformation.of(String.class))) {
            harness.setStateBackend(
                    rocksDb ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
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

    private static List<Object> run(String input) throws Exception {
        return run(input, false, false);
    }

    @Test
    void aStandaloneRequestIsAnsweredWithoutAChat() throws Exception {
        assertThat(run("direct")).containsExactly("direct:echo:direct");

        assertThat(MODEL_CALLS.get()).isZero();
        assertThat(RESPONSES).hasSize(1);
        ToolResponseEvent response = RESPONSES.get(0);
        assertThat(response.getChatRequestId()).isNull();
        assertThat(response.getAttributes()).doesNotContainKey("chat_request_id");
        assertThat(response.getUserContext()).isEqualTo(Map.of("who", "app"));
        assertThat(response.getResponses()).containsOnlyKeys("d1");
        assertThat(response.getSuccess()).containsEntry("d1", true);
    }

    @Test
    void aFailedStandaloneCallIsReportedToTheApplicationAndDoesNotFailTheJob() throws Exception {
        assertThat(run("failing")).hasSize(1);

        assertThat(MODEL_CALLS.get()).isZero();
        assertThat(RESPONSES).hasSize(1);
        ToolResponseEvent response = RESPONSES.get(0);
        assertThat(response.getSuccess()).containsEntry("d1", false);
        assertThat(response.getError().get("d1").toString()).contains("boom failed");
        assertThat(response.getChatRequestId()).isNull();
        assertThat(response.getUserContext()).isEqualTo(Map.of("who", "app"));
    }

    @Test
    void aChatStillRunsItsToolLoopAndCarriesItsRequestId() throws Exception {
        assertThat(run("chat"))
                .containsExactlyInAnyOrder("chat:echo:chat", "chat-answer:answer:tool");

        assertThat(MODEL_CALLS.get()).isEqualTo(2);
        assertThat(RESPONSES)
                .singleElement()
                .satisfies(
                        response ->
                                assertThat(response.getChatRequestId()).isEqualTo(chatRequestId));
    }

    @Test
    void aStandaloneRequestAndAChatInOneRunBothFinishAndStayApart() throws Exception {
        assertThat(run("mixed"))
                .containsExactlyInAnyOrder(
                        "direct:echo:direct", "chat:echo:chat", "chat-answer:answer:tool");

        // Two model calls: the chat's request, and its answer after its own tool result.
        assertThat(MODEL_CALLS.get()).isEqualTo(2);
        assertThat(MODEL_INPUTS).containsExactly("", "echo:chat");
        assertThat(MODEL_INPUTS.toString()).doesNotContain("direct");
        assertThat(RESPONSES).hasSize(2);
        assertThat(RESPONSES)
                .filteredOn(response -> response.getChatRequestId() == null)
                .singleElement()
                .satisfies(
                        response ->
                                assertThat(response.getResponses().get("d1").getText())
                                        .isEqualTo("echo:direct"));
        assertThat(RESPONSES)
                .filteredOn(response -> response.getChatRequestId() != null)
                .singleElement()
                .satisfies(
                        response ->
                                assertThat(response.getChatRequestId()).isEqualTo(chatRequestId));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRequestBuiltWithUnmodifiableNestedCollectionsSurvivesTheStateBackend(boolean rocksDb)
            throws Exception {
        assertThat(run("immutable", rocksDb, false)).containsExactly("direct:joined:a,b");

        assertThat(MODEL_CALLS.get()).isZero();
        assertThat(RESPONSES)
                .singleElement()
                .satisfies(response -> assertThat(response.getSuccess()).containsEntry("d1", true));
    }

    @Test
    void aChatResponseWithNoSavedContextFailsTheJobNamingBothIds() {
        assertThatThrownBy(() -> run("foreign"))
                .satisfies(
                        error ->
                                assertThat(stackOf(error))
                                        .contains("Missing chat context for tool request")
                                        .contains(foreignToolRequestId.toString())
                                        .contains(foreignChatRequestId.toString()));

        assertThat(MODEL_CALLS.get()).isZero();
    }

    @Test
    void aChatResponseWhoseConversationWasLostFailsTheJobWithoutAnotherModelCall() {
        assertThatThrownBy(() -> run("lost-conversation", false, true))
                .satisfies(
                        error ->
                                assertThat(stackOf(error))
                                        .contains("Missing chat context for tool request")
                                        .contains(chatRequestId.toString()));

        // The model answered the first turn only; it never saw the tool result.
        assertThat(MODEL_CALLS.get()).isEqualTo(1);
    }

    private static String stackOf(Throwable error) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            text.append(cause).append('\n');
        }
        return text.toString();
    }
}
