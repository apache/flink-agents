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
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.flink.agents.api.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.agents.ReActLoopBudget;
import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.decision.DecisionRequest;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Construction, resetting, and serialization of optional built-in event fields. */
class BuiltInEventOptionsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void chatOptionsRoundTripAndCanBeResetToTheirDefaults() throws Exception {
        ChatRequestEvent request = new ChatRequestEvent("model", List.of(ChatMessage.user("hi")));
        UUID id = request.getId();
        ReActLoopBudget budget = ReActLoopBudget.builder().maxTurns(3).build();
        assertThat(
                        request.withBudget(budget)
                                .withPromptArgs(Map.of("language", "English"))
                                .withOutputSchema(Map.of("type", "object"))
                                .withUserContext(Map.of())
                                .withContextManagement(ContextManagementPolicy.disabled()))
                .isSameAs(request);
        ChatRequestEvent restored = (ChatRequestEvent) roundTrip(request);
        assertThat(restored.getId()).isEqualTo(id);
        assertThat(restored.getBudget().getMaxTurns()).isEqualTo(3);
        assertThat(restored.getPromptArgs()).containsEntry("language", "English");
        assertThat(restored.getOutputSchema()).isEqualTo(Map.of("type", "object"));
        assertThat(restored.getUserContext()).isEmpty();
        assertThat(restored.getContextManagement()).isEqualTo(ContextManagementPolicy.disabled());

        request.withBudget(null)
                .withPromptArgs(null)
                .withOutputSchema(null)
                .withUserContext(null)
                .withContextManagement(null);
        assertThat(request.getId()).isEqualTo(id);
        assertThat(roundTrip(request).getAttributes())
                .isEqualTo(
                        new ChatRequestEvent("model", List.of(ChatMessage.user("hi")))
                                .getAttributes());
    }

    @Test
    void requestUserContextCanBeClearedWithoutLeavingANullAttribute() throws Exception {
        Map<String, Object> context = Map.of("request", "one");
        DecisionRequest decision =
                new DecisionRequest(
                        "input", Map.of("urgent", DecisionRequest.Question.predicate("Urgent?")));
        List<Event> requests =
                List.of(
                        new DecisionRequestEvent("model", decision)
                                .withUserContext(context)
                                .withUserContext(null),
                        new ToolRequestEvent("model", List.of())
                                .withUserContext(context)
                                .withUserContext(null),
                        new ContextRetrievalRequestEvent("query", "store")
                                .withUserContext(context)
                                .withUserContext(null));
        for (Event request : requests) {
            assertThat(roundTrip(request).getAttributes()).doesNotContainKey("user_context");
        }
    }

    @Test
    void decisionParametersCanBeReplacedAndReset() throws Exception {
        DecisionRequest decision =
                new DecisionRequest(
                        "input", Map.of("urgent", DecisionRequest.Question.predicate("Urgent?")));
        DecisionRequestEvent request = new DecisionRequestEvent("model", decision);
        assertThat(request.withRequestParams(Map.of("temperature", 0.5))).isSameAs(request);
        assertThat(((DecisionRequestEvent) roundTrip(request)).getRequestParams())
                .containsEntry("temperature", 0.5);
        request.withRequestParams(null);
        assertThat(((DecisionRequestEvent) roundTrip(request)).getRequestParams()).isEmpty();
    }

    @Test
    void invalidRetrievalLimitDoesNotReplaceThePreviousValue() throws Exception {
        ContextRetrievalRequestEvent request = new ContextRetrievalRequestEvent("query", "store");
        assertThat(request.getMaxResults()).isEqualTo(3);
        assertThat(request.withMaxResults(5)).isSameAs(request);
        assertThatThrownBy(() -> request.withMaxResults(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(((ContextRetrievalRequestEvent) roundTrip(request)).getMaxResults())
                .isEqualTo(5);
    }

    @Test
    void routingOptionsKeepDetachedMetadataAndCanBeCleared() throws Exception {
        List<String> tiers = new ArrayList<>(List.of("small"));
        Map<String, Object> metadata = new HashMap<>(Map.of("tiers", tiers));
        ModelRoutingEvent event =
                new ModelRoutingEvent(
                        UUID.randomUUID(),
                        "router",
                        List.of("small"),
                        "small",
                        ModelRoutingEvent.SOURCE_STRATEGY,
                        false);
        assertThat(
                        event.withReason("fast")
                                .withScore(0.9)
                                .withDecisionMs(2.0)
                                .withMetadata(metadata))
                .isSameAs(event);
        tiers.add("large");
        metadata.put("extra", true);
        ModelRoutingEvent restored = (ModelRoutingEvent) roundTrip(event);
        assertThat(restored.getMetadata()).isEqualTo(Map.of("tiers", List.of("small")));
        assertThat(restored.getReason()).isEqualTo("fast");
        assertThat(restored.getScore()).isEqualTo(0.9);
        assertThat(restored.getDecisionMs()).isEqualTo(2.0);

        event.withReason(null).withScore(null).withDecisionMs(null).withMetadata(null);
        restored = (ModelRoutingEvent) roundTrip(event);
        assertThat(restored.getAttributes()).doesNotContainKeys("reason", "score", "decision_ms");
        assertThat(restored.getMetadata()).isEmpty();
    }

    @Test
    void clearedMemorySetsAreCopiedAndResetIndependentlyOfTheUpdate() throws Exception {
        List<String> cleared = new ArrayList<>(List.of("old"));
        LongTermUpdateEvent event = new LongTermUpdateEvent("key", Map.of("new", Map.of("id", 1)));
        assertThat(event.withClearedSets(cleared)).isSameAs(event);
        cleared.add("another");
        assertThat(((LongTermUpdateEvent) roundTrip(event)).getClearedSets())
                .containsExactly("old");
        event.withClearedSets(null);
        assertThat(((LongTermUpdateEvent) roundTrip(event)).getClearedSets()).isEmpty();
        assertThat(event.getAttr("value")).isEqualTo(Map.of("new", Map.of("id", 1)));
    }

    @Test
    void responseOptionsPreserveFailureAndRequestIdentity() throws Exception {
        UUID requestId = UUID.randomUUID();
        ChatResponseEvent chat = ChatResponseEvent.failed(requestId, "failed");
        assertThat(chat.getRetryCount()).isZero();
        assertThat(chat.getTotalRetryWaitMs()).isZero();
        assertThat(chat.withRetryCount(2).withTotalRetryWaitMs(10)).isSameAs(chat);
        ChatResponseEvent restored = (ChatResponseEvent) roundTrip(chat);
        assertThat(restored.isFailed()).isTrue();
        assertThat(restored.getRequestId()).isEqualTo(requestId);
        assertThat(restored.getError()).isEqualTo("failed");
        assertThat(restored.getRetryCount()).isEqualTo(2);
        assertThat(restored.getTotalRetryWaitMs()).isEqualTo(10);

        DecisionResponseEvent decision =
                DecisionResponseEvent.failed(requestId, "failed")
                        .withRetryCount(2)
                        .withTotalRetryWaitMs(10);
        DecisionResponseEvent restoredDecision = (DecisionResponseEvent) roundTrip(decision);
        assertThat(restoredDecision.getRetryCount()).isEqualTo(2);
        assertThat(restoredDecision.getTotalRetryWaitMs()).isEqualTo(10);
        assertThat(restoredDecision.getRequestId()).isEqualTo(requestId);
        assertThat(restoredDecision.getError()).isEqualTo("failed");
    }

    @Test
    void directToolRequestRoundTripsWithoutModel() throws Exception {
        ToolRequestEvent restored = (ToolRequestEvent) roundTrip(new ToolRequestEvent(List.of()));
        assertThat(restored.getModel()).isNull();
        assertThat(restored.getAttributes()).doesNotContainKey("model");
    }

    @Test
    void toolEventsCarryAnOptionalChatRequestIdThatSurvivesJson() throws Exception {
        UUID chatRequestId = UUID.randomUUID();
        ToolRequestEvent request =
                new ToolRequestEvent("model", List.of(new ToolCallBlock("c", "echo", Map.of())));
        ToolResponseEvent response =
                new ToolResponseEvent(
                        request.getId(),
                        Map.of("c", ToolResponse.text("ok")),
                        Map.of("c", true),
                        Map.of());
        // Unset: the key is absent, not a null value.
        assertThat(request.getChatRequestId()).isNull();
        assertThat(response.getChatRequestId()).isNull();
        assertThat(roundTrip(request).getAttributes()).doesNotContainKey("chat_request_id");
        assertThat(roundTrip(response).getAttributes()).doesNotContainKey("chat_request_id");

        assertThat(request.withChatRequestId(chatRequestId)).isSameAs(request);
        assertThat(response.withChatRequestId(chatRequestId)).isSameAs(response);
        // After JSON the attribute is a string; the typed reader still returns a UUID.
        assertThat(((ToolRequestEvent) roundTrip(request)).getChatRequestId())
                .isEqualTo(chatRequestId);
        assertThat(((ToolResponseEvent) roundTrip(response)).getChatRequestId())
                .isEqualTo(chatRequestId);
        assertThat(ToolRequestEvent.fromEvent(roundTrip(request)).getChatRequestId())
                .isEqualTo(chatRequestId);

        request.withChatRequestId(null);
        response.withChatRequestId(null);
        assertThat(request.getChatRequestId()).isNull();
        assertThat(response.getChatRequestId()).isNull();
        assertThat(roundTrip(request).getAttributes()).doesNotContainKey("chat_request_id");
        assertThat(roundTrip(response).getAttributes()).doesNotContainKey("chat_request_id");
    }

    @Test
    void toolRequestCopiesArraysOfConcreteCollections() {
        LinkedList<String> items = new LinkedList<>(List.of("original"));
        LinkedList<?>[] lists = {null, items};
        ToolCallBlock call = new ToolCallBlock("id", "lookup", Map.of("lists", lists));
        ToolRequestEvent request = new ToolRequestEvent("m", List.of(call));
        items.clear();

        Object[] copied = (Object[]) request.getToolCalls().get(0).getInput().get("lists");
        assertThat(copied).containsExactly(null, List.of("original"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolRequestDetachesCallsFromUnmodifiableNestedCollections() {
        List<Object> nestedList = new ArrayList<>(List.of("a"));
        Map<String, Object> nestedMap = new HashMap<>(Map.of("k", "v"));
        Map<String, Object> input = new HashMap<>();
        input.put("list", Collections.unmodifiableList(nestedList));
        input.put("map", Collections.unmodifiableMap(nestedMap));
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("tags", Collections.unmodifiableList(List.of("t")));
        ToolRequestEvent request =
                new ToolRequestEvent(
                        "model",
                        List.of(
                                new ToolCallBlock(
                                        "c",
                                        "echo",
                                        Collections.unmodifiableMap(input),
                                        Collections.unmodifiableMap(metadata))));

        ToolCallBlock stored = request.getToolCalls().get(0);
        assertThat(stored.getInput()).isEqualTo(input);
        assertThat(stored.getMetadata()).isEqualTo(metadata);
        ((List<Object>) request.getAttr("tool_calls")).add(stored);
        // Kryo restores queued events from state; it cannot rebuild unmodifiable collections.
        stored.getInput().put("added", 1);
        stored.getMetadata().put("added", 1);
        ((List<Object>) stored.getInput().get("list")).add("b");
        ((Map<String, Object>) stored.getInput().get("map")).put("k2", "v2");
        ((List<Object>) stored.getMetadata().get("tags")).add("u");
        // The caller's collections are not shared with the event.
        assertThat(nestedList).containsExactly("a");
        assertThat(nestedMap).containsOnlyKeys("k");
        assertThat(input).doesNotContainKey("added");
    }

    private static Event roundTrip(Event event) throws Exception {
        return Event.fromJson(MAPPER.writeValueAsString(event));
    }
}
