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
package org.apache.flink.agenticstreams.integrations.chatmodels.watsonx;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Live tests for {@link WatsonxChatModelConnection} against the real watsonx.ai service.
 *
 * <p>The test requires {@code WATSONX_URL}, either {@code WATSONX_API_KEY} or {@code
 * WATSONX_TOKEN}, and either {@code WATSONX_PROJECT_ID} or {@code WATSONX_SPACE_ID}. Override the
 * model with {@code WATSONX_CHAT_MODEL} if the default is not available in your region.
 */
@EnabledIf("credentialsAvailable")
class WatsonxChatModelLiveTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    /** Flat output schema for the live structured-output call. */
    public static class Answer {
        public String verdict;
        public int score;
    }

    static boolean credentialsAvailable() {
        return isSet("WATSONX_URL")
                && (isSet("WATSONX_API_KEY") || isSet("WATSONX_TOKEN"))
                && (isSet("WATSONX_PROJECT_ID") || isSet("WATSONX_SPACE_ID"));
    }

    private static boolean isSet(String name) {
        String value = System.getenv(name);
        return value != null && !value.isBlank();
    }

    private static String model() {
        String model = System.getenv("WATSONX_CHAT_MODEL");
        return model != null ? model : WatsonxChatModelSetup.DEFAULT_MODEL;
    }

    private static WatsonxChatModelConnection connection() {
        return new WatsonxChatModelConnection(
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelConnection.class.getName())
                        .build(),
                NOOP);
    }

    @Test
    @DisplayName("Basic chat returns a non-empty assistant message")
    void testBasicChat() {
        ChatResult response =
                connection()
                        .chat(
                                List.of(
                                        new ChatMessage(
                                                MessageRole.USER,
                                                "Say hello in one short sentence.")),
                                List.of(),
                                Map.of("model", model(), "max_completion_tokens", 100));

        assertThat(response.getMessage().getRole()).isEqualTo(MessageRole.ASSISTANT);
        assertThat(response.getText()).isNotBlank();
        assertThat(response.getUsage().getPromptTokens()).isNotNull();
        assertThat(response.getUsage().getCompletionTokens()).isNotNull();
    }

    @Test
    @DisplayName("A POJO output schema comes back as content that deserializes into it")
    void testChatWithOutputSchema() throws Exception {
        ChatResult response =
                connection()
                        .chat(
                                List.of(
                                        new ChatMessage(
                                                MessageRole.USER,
                                                "Rate the sentence \"the build is green\" and"
                                                        + " report a verdict and a score.")),
                                List.of(),
                                Map.of("model", model(), "max_completion_tokens", 200),
                                Answer.class);

        // This is the only check that the schema was applied rather than answered with prose. A
        // reply that does not deserialize is a result to investigate rather than a diagnosis on
        // its own: the schema may not have been enforced, or may not have described the type the
        // caller passed, or the reply may carry a property the schema permits — no
        // additionalProperties: false is sent — but this reader rejects.
        assertThat(response.getText()).isNotBlank();
        Answer answer = new ObjectMapper().readValue(response.getText(), Answer.class);
        assertThat(answer.verdict).isNotNull();
    }
}
