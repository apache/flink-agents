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

package org.apache.flink.agenticstreams.plan.resourceprovider;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.UrlSource;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class PythonSerializableResourceProviderTest {

    @Test
    void restoresTextTemplateAsLocalPrompt() throws Exception {
        PythonSerializableResourceProvider provider =
                promptProvider(Map.of("template", "Hello, {name}!"));
        ResourceContext context = mock(ResourceContext.class);

        Prompt prompt = (Prompt) provider.provide(context);

        assertThat(provider.provide(mock(ResourceContext.class))).isNotSameAs(prompt);
        assertThat(prompt).isExactlyInstanceOf(Prompt.LocalPrompt.class);
        assertThat(prompt.getResourceContext()).isSameAs(context);
        assertThat(prompt.formatString(Map.of("name", "Bob"))).isEqualTo("Hello, Bob!");
    }

    @Test
    void restoresMessageTemplateAsLocalPrompt() throws Exception {
        // The exact shape the Python side produces: LocalPrompt.model_dump() serializes each
        // template ChatMessage with a `blocks` list (no `content` field) and keeps absent
        // optional media fields as explicit nulls.
        Map<String, Object> systemMessage =
                messageDump("system", List.of(textBlockDump("You are a helpful assistant.")));
        Map<String, Object> userMessage =
                messageDump(
                        "user",
                        List.of(
                                textBlockDump("Hello! What's in {subject}?"),
                                imageBlockDump("image/png", "https://example.org/cat.png")));

        Prompt prompt = restorePrompt(Map.of("template", List.of(systemMessage, userMessage)));

        assertThat(prompt).isExactlyInstanceOf(Prompt.LocalPrompt.class);
        List<ChatMessage> formattedMessages =
                prompt.formatMessages(MessageRole.SYSTEM, Map.of("subject", "this picture"));
        assertThat(formattedMessages).hasSize(2);
        assertThat(formattedMessages.get(0).getRole()).isEqualTo(MessageRole.SYSTEM);
        assertThat(formattedMessages.get(0).getText()).isEqualTo("You are a helpful assistant.");
        assertThat(formattedMessages.get(1).getRole()).isEqualTo(MessageRole.USER);
        assertThat(formattedMessages.get(1).getText()).isEqualTo("Hello! What's in this picture?");
        assertThat(formattedMessages.get(1).getBlocks()).hasSize(2);
        assertThat(formattedMessages.get(1).getBlocks().get(1))
                .isInstanceOf(ImageBlock.class)
                .satisfies(
                        block -> {
                            ImageBlock image = (ImageBlock) block;
                            assertThat(image.getMediaType()).isEqualTo("image/png");
                            assertThat(image.getSource())
                                    .isEqualTo(new UrlSource("https://example.org/cat.png"));
                        });
    }

    @Test
    void omittedBlocksDefaultToEmptyButExplicitNullIsRejected() throws Exception {
        Map<String, Object> message = messageDump("user", null);
        Map<String, Object> serialized = Map.of("template", List.of(message));
        assertThatThrownBy(() -> restorePrompt(serialized))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("blocks");

        message.remove("blocks");
        assertThat(
                        restorePrompt(serialized)
                                .formatMessages(MessageRole.USER, Map.of())
                                .get(0)
                                .getBlocks())
                .isEmpty();
    }

    @Test
    void doesNotTreatCustomPythonPromptsAsLocalTemplates() {
        PythonSerializableResourceProvider provider =
                new PythonSerializableResourceProvider(
                        "greeting",
                        ResourceType.PROMPT,
                        "custom",
                        "DynamicPrompt",
                        Map.of("template", "Hello"));

        assertThatThrownBy(() -> provider.provide(mock(ResourceContext.class)))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("custom.DynamicPrompt");
    }

    @Test
    void rejectsMissingOrInvalidTemplates() {
        assertThatThrownBy(() -> restorePrompt(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("template");
        assertThatThrownBy(() -> restorePrompt(Map.of("template", List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Messages cannot be empty");
        assertThatThrownBy(() -> restorePrompt(Map.of("template", 123)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("template");
        assertThatThrownBy(() -> restorePrompt(Map.of("template", List.of("invalid"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("template");
    }

    private static Prompt restorePrompt(Map<String, Object> serialized) throws Exception {
        return (Prompt) promptProvider(serialized).provide(mock(ResourceContext.class));
    }

    private static PythonSerializableResourceProvider promptProvider(
            Map<String, Object> serialized) {
        return new PythonSerializableResourceProvider(
                "greeting",
                ResourceType.PROMPT,
                "flink_agentic_streams.api.prompts.prompt",
                "LocalPrompt",
                serialized);
    }

    private static Map<String, Object> messageDump(String role, List<Map<String, Object>> blocks) {
        Map<String, Object> message = new HashMap<>();
        message.put("role", role);
        message.put("blocks", blocks);
        message.put("metadata", new HashMap<>());
        return message;
    }

    private static Map<String, Object> textBlockDump(String text) {
        Map<String, Object> block = new HashMap<>();
        block.put("type", "text");
        block.put("text", text);
        return block;
    }

    private static Map<String, Object> imageBlockDump(String mediaType, String url) {
        Map<String, Object> block = new HashMap<>();
        block.put("type", "image");
        block.put("media_type", mediaType);
        Map<String, Object> source = new HashMap<>();
        source.put("type", "url");
        source.put("url", url);
        block.put("source", source);
        block.put("name", null);
        block.put("size_bytes", null);
        block.put("sha256", null);
        return block;
    }
}
