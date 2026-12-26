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
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.plan.AgentPlan;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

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
                                                "chat-call",
                                                "echo",
                                                new HashMap<>(Map.of("value", "chat"))))));
            }
            return new ChatResult(ChatMessage.assistant("answer:" + messages.get(0).getText()));
        }
    }

    public static String echo(@ToolParam(name = "value") String value) {
        return "echo:" + value;
    }

    public static String boom(@ToolParam(name = "value") String value) {
        throw new IllegalStateException("boom failed");
    }

    private static Map<String, Object> args(String value) {
        Map<String, Object> input = new HashMap<>();
        input.put("value", value);
        return input;
    }

    private static ToolRequestEvent direct(String tool) {
        Map<String, Object> input = new HashMap<>();
        input.put("value", "direct");
        return new ToolRequestEvent(List.of(new ToolCallBlock("d1", tool, input)))
                .withUserContext(Map.of("who", "app"));
    }

    public static void caller(Event event, RunnerContext ctx) throws Exception {
        switch (String.valueOf(InputEvent.fromEvent(event).getInput())) {
            case "direct":
                ctx.sendEvent(direct("echo"));
                break;
            case "failing":
                ctx.sendEvent(direct("boom"));
                break;
            case "batch":
                ctx.sendEvent(
                        new ToolRequestEvent(
                                List.of(
                                        new ToolCallBlock("b1", "echo", args("one")),
                                        new ToolCallBlock("b2", "absent", args("two")),
                                        new ToolCallBlock("b3", "boom", args("three")),
                                        new ToolCallBlock("b4", "echo", args("four")))));
                break;
            case "app":
                ctx.sendEvent(
                        new ToolResponseEvent(
                                UUID.randomUUID(),
                                Collections.unmodifiableList(
                                        new ArrayList<>(
                                                List.of(
                                                        ToolResponse.text("a")
                                                                .withMetadata(
                                                                        Collections.unmodifiableMap(
                                                                                new HashMap<>(
                                                                                        Map.of(
                                                                                                "k",
                                                                                                "v"))))
                                                                .withCall("a1", "t"),
                                                        ToolResponse.error("b")
                                                                .withCall("a2", "t"))))));
                break;
            case "mixed":
                ChatRequestEvent request =
                        new ChatRequestEvent("model", List.of(ChatMessage.user("tool")));
                chatRequestId = request.getId();
                ctx.sendEvent(request);
                ctx.sendEvent(direct("echo"));
                break;
            case "foreign":
                foreignToolRequestId = UUID.randomUUID();
                foreignChatRequestId = UUID.randomUUID();
                ctx.sendEvent(
                        new ToolResponseEvent(
                                        foreignToolRequestId,
                                        List.of(ToolResponse.text("x").withCall("c", "tool")))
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
                response.getResponses().get(0).isSuccess()
                        ? response.getResponses().get(0).getText()
                        : "failed:" + response.getResponses().get(0).getError();
        ctx.sendEvent(new OutputEvent(source + ":" + text));
    }

    public static void onChatResponse(Event event, RunnerContext ctx) {
        ctx.sendEvent(
                new OutputEvent(
                        "chat-answer:"
                                + ChatResponseEvent.fromEvent(event).getResponse().getText()));
    }

    private static AgentPlan plan(boolean withModel) throws Exception {
        Agent agent = new Agent();
        if (withModel) {
            agent.addResource(
                    "model",
                    ResourceType.CHAT_MODEL,
                    ResourceDescriptor.Builder.newBuilder(Model.class.getName())
                            .addInitialArgument("connection", "test")
                            .addInitialArgument("tools", List.of("echo", "boom"))
                            .build());
        }
        agent.addResource(
                "echo",
                ResourceType.TOOL,
                Tool.fromMethod(StandaloneToolRequestTest.class.getMethod("echo", String.class)));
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
        return new AgentPlan(agent);
    }

    private static List<Object> run(String input, boolean rocksDb) throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(plan(input.equals("mixed")), true),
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
        return run(input, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStandaloneRequestIsAnsweredWithoutAChat(boolean rocksDb) throws Exception {
        assertThat(run("direct", rocksDb)).containsExactly("direct:echo:direct");

        assertThat(MODEL_CALLS.get()).isZero();
        assertThat(RESPONSES).hasSize(1);
        ToolResponseEvent response = RESPONSES.get(0);
        assertThat(response.getChatRequestId()).isNull();
        assertThat(response.getAttributes()).doesNotContainKey("chat_request_id");
        assertThat(response.getUserContext()).isEqualTo(Map.of("who", "app"));
        assertThat(response.getResponses()).hasSize(1);
        assertThat(response.getResponses().get(0).isSuccess()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMixedBatchIsAnsweredInRequestOrderWithEachCallsOwnFailure(boolean rocksDb)
            throws Exception {
        run("batch", rocksDb);

        assertThat(RESPONSES).hasSize(1);
        List<ToolResponse> responses = RESPONSES.get(0).getResponses();
        assertThat(responses)
                .extracting(
                        ToolResponse::getCallId, ToolResponse::getToolName, ToolResponse::isSuccess)
                .containsExactly(
                        tuple("b1", "echo", true),
                        tuple("b2", "absent", false),
                        tuple("b3", "boom", false),
                        tuple("b4", "echo", true));
        assertThat(responses.get(0).getText()).isEqualTo("echo:one");
        assertThat(responses.get(2).getText()).isEqualTo("Tool boom execution failed.");
        assertThat(responses.get(2).getError()).contains("boom failed");
        assertThat(responses.get(3).getText()).isEqualTo("echo:four");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anApplicationBuiltResponseEventWithImmutableInputSurvivesTheOperatorState(boolean rocksDb)
            throws Exception {
        assertThat(run("app", rocksDb)).containsExactly("direct:a");

        assertThat(RESPONSES).hasSize(1);
        assertThat(RESPONSES.get(0).getResponses())
                .extracting(ToolResponse::getCallId, ToolResponse::isSuccess)
                .containsExactly(tuple("a1", true), tuple("a2", false));
        assertThat(RESPONSES.get(0).getResponses().get(0).getMetadata()).containsEntry("k", "v");
    }

    @Test
    void aFailedStandaloneCallIsReportedToTheApplicationAndDoesNotFailTheJob() throws Exception {
        assertThat(run("failing")).hasSize(1);

        assertThat(MODEL_CALLS.get()).isZero();
        assertThat(RESPONSES).hasSize(1);
        ToolResponseEvent response = RESPONSES.get(0);
        assertThat(response.getResponses().get(0).isSuccess()).isFalse();
        assertThat(response.getResponses().get(0).getError()).contains("boom failed");
        assertThat(response.getChatRequestId()).isNull();
        assertThat(response.getUserContext()).isEqualTo(Map.of("who", "app"));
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
                                assertThat(response.getResponses().get(0).getText())
                                        .isEqualTo("echo:direct"));
        assertThat(RESPONSES)
                .filteredOn(response -> response.getChatRequestId() != null)
                .singleElement()
                .satisfies(
                        response ->
                                assertThat(response.getChatRequestId()).isEqualTo(chatRequestId));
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

    private static String stackOf(Throwable error) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            text.append(cause).append('\n');
        }
        return text.toString();
    }
}
