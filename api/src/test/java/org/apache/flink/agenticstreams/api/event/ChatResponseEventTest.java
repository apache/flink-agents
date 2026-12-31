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
package org.apache.flink.agenticstreams.api.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChatResponseEventTest {
    @Test
    void restoredResponseRetainsStructuredOutputAndRouting() throws Exception {
        ChatResponseEvent event =
                ChatResponseEvent.success(
                        UUID.randomUUID(), new ChatResult(ChatMessage.assistant("ok")));
        event.withStructuredOutput(Map.of("answer", 42));
        event.withRoutingMetadata(Map.of("final_model", "selected"));
        ChatResponseEvent restored =
                (ChatResponseEvent) Event.fromJson(new ObjectMapper().writeValueAsString(event));
        assertThat(restored.getResponse().getText()).isEqualTo("ok");
        assertThat(restored.getStructuredOutput()).isEqualTo(Map.of("answer", 42));
        assertThat(restored.getRoutingMetadata()).isEqualTo(Map.of("final_model", "selected"));
    }

    @Test
    void failureSurvivesEventSerializationWithoutCallingResponseGetter() throws Exception {
        UUID requestId = UUID.randomUUID();
        ChatResponseEvent original =
                ChatResponseEvent.failed(requestId, "TimeoutException: timed out")
                        .withRetryCount(2)
                        .withTotalRetryWaitMs(3);
        ChatResponseEvent restored =
                ChatResponseEvent.fromEvent(
                        Event.fromJson(new ObjectMapper().writeValueAsString(original)));
        assertThat(restored.getId()).isEqualTo(original.getId());
        assertThat(restored.isFailed()).isTrue();
        assertThat(restored.getError()).isEqualTo("TimeoutException: timed out");
        assertThat(restored.getRetryCount()).isEqualTo(2);
        assertThat(restored.getTotalRetryWaitMs()).isEqualTo(3);
        assertThatThrownBy(restored::getResponse)
                .isInstanceOfSatisfying(
                        ChatResponseEvent.ChatResponseException.class,
                        e -> assertThat(e.getRequestId()).isEqualTo(requestId))
                .hasMessage("TimeoutException: timed out");
    }

    @Test
    void successHasResponseButNoError() throws Exception {
        ChatResponseEvent restored =
                ChatResponseEvent.fromEvent(
                        Event.fromJson(
                                new ObjectMapper()
                                        .writeValueAsString(
                                                ChatResponseEvent.success(
                                                        UUID.randomUUID(),
                                                        new ChatResult(
                                                                org.apache.flink.agenticstreams.api
                                                                        .chat.messages.ChatMessage
                                                                        .assistant(
                                                                                List.of(
                                                                                        new TextBlock(
                                                                                                "ok"))))))));
        assertThat(restored.isSuccess()).isTrue();
        assertThat(restored.getResponse().getText()).isEqualTo("ok");
        assertThat(restored.getStructuredOutput()).isNull();
        assertThat(restored.getRoutingMetadata()).isNull();
        assertThatThrownBy(restored::getError).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsMissingStatusAndConflictingPayloads() {
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("request_id", UUID.randomUUID());
        attrs.put(
                "response",
                new ChatResult(
                        org.apache.flink.agenticstreams.api.chat.messages.ChatMessage.assistant(
                                List.of(new TextBlock("ok")))));
        assertThatThrownBy(() -> new ChatResponseEvent(UUID.randomUUID(), attrs))
                .isInstanceOf(IllegalArgumentException.class);
        attrs.put("status", ChatResponseEvent.FAILED);
        attrs.put("error", "failure");
        assertThatThrownBy(() -> new ChatResponseEvent(UUID.randomUUID(), attrs))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChatResponseEvent.failed(UUID.randomUUID(), ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reactConsumerPropagatesUnhandledFailure() {
        ChatResponseEvent response = ChatResponseEvent.failed(UUID.randomUUID(), "provider failed");
        assertThatThrownBy(
                        () ->
                                org.apache.flink.agenticstreams.api.agents.ReActAgent.stopAction(
                                        response, null))
                .isInstanceOf(ChatResponseEvent.ChatResponseException.class)
                .hasMessage("provider failed");
    }
}
