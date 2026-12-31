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

package org.apache.flink.agenticstreams.api.chat.model;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests for how {@link BaseChatModelSetup} renders its bound prompt. */
class BaseChatModelSetupPromptTest {

    private static class StubChatSetup extends TestingChatSetup {
        StubChatSetup(ResourceDescriptor descriptor, Map<String, Resource> resources) {
            super(descriptor, TestResourceContexts.fromGetResource((n, t) -> resources.get(n)));
        }

        @Override
        public Map<String, Object> getParameters() {
            return new HashMap<>();
        }
    }

    private static class StubConnection extends BaseChatModelConnection {
        List<ChatMessage> capturedMessages;

        StubConnection() {
            super(new ResourceDescriptor("X", Map.of()), null);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
            this.capturedMessages = new ArrayList<>(messages);
            return new ChatResult(ChatMessage.assistant(List.of(new TextBlock("ok"))));
        }
    }

    private static List<ChatMessage> chatWith(Prompt prompt) throws Exception {
        StubConnection connection = new StubConnection();
        Map<String, Resource> resources = Map.of("conn", connection, "prompt", prompt);
        StubChatSetup setup =
                new StubChatSetup(
                        new ResourceDescriptor(
                                "X", Map.of("connection", "conn", "prompt", "prompt")),
                        resources);
        setup.open();
        setup.chat(
                ChatRequest.builder()
                        .messages(List.of(ChatMessage.user("hi")))
                        .promptArgs(Map.of("key", "value"))
                        .build());
        return connection.capturedMessages;
    }

    @Test
    void textPromptIsSentAsSystemMessage() throws Exception {
        List<ChatMessage> sent = chatWith(Prompt.fromText("Task: {key}"));

        assertThat(sent)
                .extracting(ChatMessage::getRole)
                .containsExactly(MessageRole.SYSTEM, MessageRole.USER);
        assertThat(sent.get(0).getText()).isEqualTo("Task: value");
    }

    @Test
    void messagesPromptKeepsItsRoles() throws Exception {
        List<ChatMessage> sent =
                chatWith(
                        Prompt.fromMessages(
                                List.of(
                                        new ChatMessage(MessageRole.USER, "Context: {key}"),
                                        new ChatMessage(MessageRole.ASSISTANT, "Noted."))));

        assertThat(sent)
                .extracting(ChatMessage::getRole)
                .containsExactly(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER);
        assertThat(sent.get(0).getText()).isEqualTo("Context: value");
    }
}
