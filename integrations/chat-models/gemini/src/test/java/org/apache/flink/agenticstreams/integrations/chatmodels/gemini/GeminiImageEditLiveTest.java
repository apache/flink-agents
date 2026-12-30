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

package org.apache.flink.agenticstreams.integrations.chatmodels.gemini;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs a real two-turn image edit through {@link GeminiChatModelSetup}, to check that the service
 * returns an image the connection keeps, and accepts that response again in the conversation
 * history. The setup's defaults must work for image models, which do not support an output limit.
 *
 * <p>Skipped unless {@code GEMINI_API_KEY} is set. {@code GEMINI_BASE_URL} and {@code
 * GEMINI_IMAGE_MODEL} (default {@code gemini-nano-banana-3}, which Google documents as validating
 * thought signatures in multi-turn edits) override the endpoint and model.
 */
class GeminiImageEditLiveTest {

    private static final String API_KEY = System.getenv("GEMINI_API_KEY");

    @BeforeAll
    static void requireCredentials() {
        assumeTrue(API_KEY != null && !API_KEY.isBlank(), "GEMINI_API_KEY is not set");
    }

    @Test
    @DisplayName("The model generates an image, then edits it from the conversation history")
    void testModelEditsImageItGenerated() throws Exception {
        ResourceDescriptor.Builder descriptor =
                ResourceDescriptor.Builder.newBuilder(GeminiChatModelConnection.class.getName())
                        .addInitialArgument("api_key", API_KEY);
        String baseUrl = System.getenv("GEMINI_BASE_URL");
        if (baseUrl != null && !baseUrl.isBlank()) {
            descriptor.addInitialArgument("base_url", baseUrl);
        }
        GeminiChatModelConnection connection =
                new GeminiChatModelConnection(
                        descriptor.build(),
                        TestResourceContexts.fromGetResource((name, type) -> null));
        String model = System.getenv("GEMINI_IMAGE_MODEL");
        GeminiChatModelSetup setup =
                new GeminiChatModelSetup(
                        ResourceDescriptor.Builder.newBuilder(GeminiChatModelSetup.class.getName())
                                .addInitialArgument("connection", "gemini")
                                .addInitialArgument(
                                        "model",
                                        model == null || model.isBlank()
                                                ? "gemini-nano-banana-3"
                                                : model)
                                .build(),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        try {
            setup.open();
            // Asking for a sentence first covers a response that starts with text.
            ChatMessage draw =
                    ChatMessage.user(
                            "Describe a red square in one sentence, then generate an image of it.");

            ChatResult first = setup.chat(ChatRequest.builder().messages(List.of(draw)).build());
            assertThat(images(first.getMessage())).isNotEmpty();

            ChatResult second =
                    setup.chat(
                            ChatRequest.builder()
                                    .messages(
                                            List.of(
                                                    draw,
                                                    first.getMessage(),
                                                    ChatMessage.user("Make it blue.")))
                                    .build());

            assertThat(images(second.getMessage())).isNotEmpty();
        } finally {
            connection.close();
        }
    }

    private static List<ImageBlock> images(ChatMessage message) {
        return message.getBlocks().stream()
                .filter(ImageBlock.class::isInstance)
                .map(ImageBlock.class::cast)
                .collect(Collectors.toList());
    }
}
