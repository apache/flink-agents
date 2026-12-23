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

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.plan.ChatFixtures;
import org.apache.flink.agents.plan.actions.ChatModelActionRoutingTest.FakeChatModel;
import org.apache.flink.agents.plan.actions.ChatModelActionRoutingTest.FakeRunnerContext;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tool requests that an application sends without a chat (issue #1694). The chat action continues
 * only the tool responses of its own tool loops; these tests assert what it sends and what the
 * model sees, not only that nothing is thrown.
 */
class ChatModelActionStandaloneToolRequestTest {
    private static final String TOOL_CALL_CONTEXT = "_TOOL_CALL_CONTEXT";
    private static final String TOOL_REQUEST_EVENT_CONTEXT = "_TOOL_REQUEST_EVENT_CONTEXT";

    /** A model that records every conversation it was shown. */
    private static final class RecordingModel extends FakeChatModel {
        final List<String> seen = new ArrayList<>();

        RecordingModel(Object... outcomes) {
            super(outcomes);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages,
                Map<String, Object> promptArgs,
                Map<String, Object> modelParams) {
            seen.add(describe(messages));
            return super.chat(messages, promptArgs, modelParams);
        }
    }

    private static Map<String, Object> lookup(String id) {
        return Map.of(
                "id",
                id,
                "type",
                "function",
                "function",
                Map.of("name", "lookup", "arguments", Map.of("q", id)));
    }

    private static ChatResult toolCall(String id) {
        return ChatFixtures.response("", List.of(lookup(id)));
    }

    private static FakeRunnerContext context(RecordingModel model) {
        return new FakeRunnerContext(null).register("m", model);
    }

    private static ToolRequestEvent lastToolRequest(FakeRunnerContext ctx) {
        Event last = ctx.sentEvents.get(ctx.sentEvents.size() - 1);
        return ToolRequestEvent.fromEvent(last);
    }

    private static ToolResponseEvent answer(ToolRequestEvent request, String text) {
        return ChatFixtures.toolResponse(
                request,
                request.getToolCalls().stream()
                        .collect(
                                Collectors.toMap(
                                        call -> call.getCallId(),
                                        call -> ToolResponse.text(text))));
    }

    /** Renders roles, texts and tool results, which {@code ChatMessage#toString} omits. */
    private static String describe(List<ChatMessage> messages) {
        return messages.stream()
                .map(
                        message ->
                                message.getRole()
                                        + ":"
                                        + message.getText()
                                        + message.getBlocks().stream()
                                                .filter(ToolResultBlock.class::isInstance)
                                                .map(block -> ((ToolResultBlock) block).getText())
                                                .collect(Collectors.joining("|")))
                .collect(Collectors.joining(";"));
    }

    @SuppressWarnings("unchecked")
    private static String memoryState(FakeRunnerContext ctx) throws Exception {
        Map<String, Object> fields = ctx.getSensoryMemory().getFields();
        StringBuilder state = new StringBuilder();
        Map<UUID, List<ChatMessage>> conversations =
                (Map<UUID, List<ChatMessage>>) fields.get(TOOL_CALL_CONTEXT);
        if (conversations != null) {
            conversations.forEach(
                    (id, messages) -> state.append(id).append('=').append(describe(messages)));
        }
        Map<UUID, Object> parked = (Map<UUID, Object>) fields.get(TOOL_REQUEST_EVENT_CONTEXT);
        if (parked != null) {
            state.append(parked.keySet());
        }
        return state.toString();
    }

    @Test
    void chatToolRequestsCarryTheChatRequestIdInEveryRound() throws Exception {
        RecordingModel model =
                new RecordingModel(toolCall("a"), toolCall("b"), ChatFixtures.response("done"));
        FakeRunnerContext ctx = context(model);
        ChatRequestEvent request = new ChatRequestEvent("m", List.of(ChatMessage.user("hi")));

        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        ToolRequestEvent first = lastToolRequest(ctx);
        assertThat(first.getChatRequestId()).isEqualTo(request.getId());

        ChatModelAction.processChatRequestOrToolResponse(answer(first, "one"), ctx);
        ToolRequestEvent second = lastToolRequest(ctx);
        assertThat(second.getId()).isNotEqualTo(first.getId());
        assertThat(second.getChatRequestId()).isEqualTo(request.getId());

        ChatModelAction.processChatRequestOrToolResponse(answer(second, "two"), ctx);
        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.getRequestId()).isEqualTo(request.getId());
        assertThat(response.getResponse().getText()).isEqualTo("done");
        assertThat(model.callCount).isEqualTo(3);
    }

    @Test
    void aStandaloneResponseIsSkippedWithoutTouchingMemory() throws Exception {
        RecordingModel model = new RecordingModel();
        FakeRunnerContext ctx = context(model);
        ToolResponseEvent standalone =
                new ToolResponseEvent(
                                UUID.randomUUID(),
                                Map.of("c", ToolResponse.text("direct")),
                                Map.of("c", true),
                                Map.of())
                        .withUserContext(Map.of("order", "1"));

        ChatModelAction.processChatRequestOrToolResponse(standalone, ctx);

        assertThat(ctx.sentEvents).isEmpty();
        assertThat(model.callCount).isZero();
        assertThat(ctx.getSensoryMemory().getFields()).isEmpty();
    }

    @Test
    void aStandaloneResponseLeavesAPendingChatUndisturbed() throws Exception {
        RecordingModel model = new RecordingModel(toolCall("a"), ChatFixtures.response("done"));
        FakeRunnerContext ctx = context(model);
        ChatRequestEvent request = new ChatRequestEvent("m", List.of(ChatMessage.user("hi")));
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        ToolRequestEvent pending = lastToolRequest(ctx);
        String before = memoryState(ctx);
        int sent = ctx.sentEvents.size();

        ChatModelAction.processChatRequestOrToolResponse(
                new ToolResponseEvent(
                        UUID.randomUUID(),
                        Map.of("zz", ToolResponse.text("STANDALONE")),
                        Map.of("zz", true),
                        Map.of()),
                ctx);

        assertThat(memoryState(ctx)).isEqualTo(before);
        assertThat(ctx.sentEvents).hasSize(sent);
        assertThat(model.callCount).isEqualTo(1);

        ChatModelAction.processChatRequestOrToolResponse(answer(pending, "chat-result"), ctx);

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.getRequestId()).isEqualTo(request.getId());
        assertThat(response.getResponse().getText()).isEqualTo("done");
        assertThat(model.callCount).isEqualTo(2);
        assertThat(model.seen.get(1)).contains("chat-result").doesNotContain("STANDALONE");
    }

    @Test
    void aChatResponseWithNoSavedContextRaisesNamingBothIds() throws Exception {
        RecordingModel model = new RecordingModel();
        FakeRunnerContext ctx = context(model);
        UUID chatRequestId = UUID.randomUUID();
        UUID toolRequestId = UUID.randomUUID();
        ToolResponseEvent lost =
                new ToolResponseEvent(
                                toolRequestId,
                                Map.of("c", ToolResponse.text("x")),
                                Map.of("c", true),
                                Map.of())
                        .withChatRequestId(chatRequestId);

        assertThatThrownBy(() -> ChatModelAction.processChatRequestOrToolResponse(lost, ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(toolRequestId.toString())
                .hasMessageContaining(chatRequestId.toString());

        assertThat(ctx.sentEvents).isEmpty();
        assertThat(model.callCount).isZero();
        assertThat(ctx.getSensoryMemory().getFields()).isEmpty();
    }

    @Test
    void aChatResponseForAnotherRequestRaisesAndKeepsThePendingChat() throws Exception {
        RecordingModel model = new RecordingModel(toolCall("a"), ChatFixtures.response("done"));
        FakeRunnerContext ctx = context(model);
        ChatRequestEvent request = new ChatRequestEvent("m", List.of(ChatMessage.user("hi")));
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        ToolRequestEvent pending = lastToolRequest(ctx);
        String before = memoryState(ctx);
        int sent = ctx.sentEvents.size();
        UUID unknownToolRequest = UUID.randomUUID();
        ToolResponseEvent other =
                new ToolResponseEvent(
                                unknownToolRequest,
                                Map.of("c", ToolResponse.text("x")),
                                Map.of("c", true),
                                Map.of())
                        .withChatRequestId(request.getId());

        assertThatThrownBy(() -> ChatModelAction.processChatRequestOrToolResponse(other, ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(unknownToolRequest.toString())
                .hasMessageContaining(request.getId().toString());

        assertThat(ctx.sentEvents).hasSize(sent);
        assertThat(model.callCount).isEqualTo(1);
        assertThat(memoryState(ctx)).isEqualTo(before);
        // The chat that is really pending can still finish.
        ChatModelAction.processChatRequestOrToolResponse(answer(pending, "ok"), ctx);
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("done");
    }

    @Test
    void crossedIdsLeaveBothPendingChatsIntact() throws Exception {
        RecordingModel model =
                new RecordingModel(toolCall("a"), toolCall("b"), ChatFixtures.response("done"));
        FakeRunnerContext ctx = context(model);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("m", List.of(ChatMessage.user("first"))), ctx);
        ToolRequestEvent first = lastToolRequest(ctx);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("m", List.of(ChatMessage.user("second"))), ctx);
        ToolRequestEvent second = lastToolRequest(ctx);
        String before = memoryState(ctx);
        ToolResponseEvent crossed =
                answer(first, "ok").withChatRequestId(second.getChatRequestId());

        assertThatThrownBy(() -> ChatModelAction.processChatRequestOrToolResponse(crossed, ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Missing chat context");

        assertThat(memoryState(ctx)).isEqualTo(before);
        assertThat(model.callCount).isEqualTo(2);
        ChatModelAction.processChatRequestOrToolResponse(answer(first, "ok"), ctx);
        assertThat(ctx.chatResponse().getRequestId()).isEqualTo(first.getChatRequestId());
    }

    @Test
    void aChatResponseWhoseConversationWasLostRaises() throws Exception {
        RecordingModel model = new RecordingModel(toolCall("a"), ChatFixtures.response("done"));
        FakeRunnerContext ctx = context(model);
        ChatRequestEvent request = new ChatRequestEvent("m", List.of(ChatMessage.user("hi")));
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        ToolRequestEvent pending = lastToolRequest(ctx);
        assertThat(ctx.getSensoryMemory().isExist(TOOL_REQUEST_EVENT_CONTEXT)).isTrue();
        ctx.getSensoryMemory().set(TOOL_CALL_CONTEXT, new java.util.HashMap<UUID, Object>());
        int sent = ctx.sentEvents.size();

        assertThatThrownBy(
                        () ->
                                ChatModelAction.processChatRequestOrToolResponse(
                                        answer(pending, "ok"), ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(pending.getId().toString())
                .hasMessageContaining(request.getId().toString());

        assertThat(ctx.sentEvents).hasSize(sent);
        assertThat(model.callCount).isEqualTo(1);
    }
}
