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

package org.apache.flink.agenticstreams.integrations.chatmodels.anthropic;

import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.Model;
import com.anthropic.models.messages.TextBlock;
import com.anthropic.models.messages.Usage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** A plain chat reply keeps the text the model returned, as the Python connection does. */
class AnthropicResponseTextTest {

    @Test
    void proseWithCodeFenceIsReturnedVerbatim() {
        String text = "Run this:\n```bash\nls -la\n```\nThen check the output.";

        ChatResult result =
                AnthropicChatUtils.convertResponse(textResponse(text), "claude-sonnet-4-6");

        assertThat(result.getText()).isEqualTo(text);
    }

    @Test
    void fencedJsonReplyIsLeftForTheStructuredOutputParser() {
        String text = "```json\n{\"answer\": 42}\n```";

        ChatResult result =
                AnthropicChatUtils.convertResponse(textResponse(text), "claude-sonnet-4-6");

        assertThat(result.getText()).isEqualTo(text);
    }

    private static Message textResponse(String text) {
        Usage usage =
                Usage.builder()
                        .inputTokens(1)
                        .outputTokens(1)
                        .cacheCreation(Optional.empty())
                        .cacheCreationInputTokens(Optional.empty())
                        .cacheReadInputTokens(Optional.empty())
                        .inferenceGeo(Optional.empty())
                        .outputTokensDetails(Optional.empty())
                        .speed(Optional.empty())
                        .serverToolUse(Optional.empty())
                        .serviceTier(Optional.empty())
                        .build();
        return Message.builder()
                .id("msg_test")
                .model(Model.of("claude-sonnet-4-6"))
                .addContent(TextBlock.builder().text(text).citations(Optional.empty()).build())
                .container(Optional.empty())
                .diagnostics(Optional.empty())
                .stopDetails(Optional.empty())
                .stopReason(Optional.empty())
                .stopSequence(Optional.empty())
                .usage(usage)
                .build();
    }
}
