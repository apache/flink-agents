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

package org.apache.flink.agenticstreams.integrations.chatmodels.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.openai.core.ObjectMappers;
import com.openai.models.chat.completions.ChatCompletionAudio;
import com.openai.models.chat.completions.ChatCompletionMessage;
import org.apache.flink.agenticstreams.api.chat.messages.AudioBlock;
import org.apache.flink.agenticstreams.api.chat.messages.Base64Source;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DocumentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agenticstreams.api.chat.messages.VideoBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests how content blocks become Chat Completions content parts. Assertions run on the serialized
 * request message, i.e. the wire shape OpenAI, Azure OpenAI and vLLM receive.
 */
class OpenAIChatCompletionsMultimodalTest {

    private static final String IMAGE_URL = "https://example.com/cat.png?sig=secret";
    private static final String BASE64 = "aGVsbG8=";

    private static JsonNode wire(ChatMessage message) {
        return ObjectMappers.jsonMapper()
                .valueToTree(OpenAIChatCompletionsUtils.convertToOpenAIMessage(message));
    }

    @Test
    void rawBytesPreservedInProviderContentParts() {
        byte[] data = {(byte) 0xff, 0, (byte) 0x80, (byte) 0xfb};
        String encoded = "/wCA+w==";
        ChatMessage raw =
                ChatMessage.user(
                        List.of(
                                ImageBlock.fromBytes("image/png", data),
                                AudioBlock.fromBytes("audio/wav", data),
                                DocumentBlock.fromBytes("application/pdf", data)));
        ChatMessage existing =
                ChatMessage.user(
                        List.of(
                                ImageBlock.fromBase64("image/png", encoded),
                                AudioBlock.fromBase64("audio/wav", encoded),
                                DocumentBlock.fromBase64("application/pdf", encoded)));
        assertThat(wire(raw)).isEqualTo(wire(existing));
        JsonNode parts = wire(raw).get("content");
        assertThat(parts.get(0).at("/image_url/url").asText())
                .isEqualTo("data:image/png;base64," + encoded);
        assertThat(parts.get(1).at("/input_audio/data").asText()).isEqualTo(encoded);
        assertThat(parts.get(2).at("/file/file_data").asText())
                .isEqualTo("data:application/pdf;base64," + encoded);
        assertThatThrownBy(
                        () ->
                                wire(
                                        ChatMessage.user(
                                                List.of(VideoBlock.fromBytes("video/mp4", data)))))
                .isInstanceOf(UnsupportedContentBlockException.class);
    }

    @Test
    @DisplayName("A text-only user message keeps plain string content")
    void testTextOnlyUserMessageKeepsStringContent() {
        JsonNode message =
                wire(ChatMessage.user(List.of(TextBlock.of("Describe "), TextBlock.of("this"))));

        assertThat(message.get("content").isTextual()).isTrue();
        assertThat(message.get("content").asText()).isEqualTo("Describe this");
    }

    @Test
    @DisplayName("User media becomes content parts in block order")
    void testUserMediaBecomesOrderedContentParts() {
        JsonNode parts =
                wire(ChatMessage.user(
                                List.of(
                                        TextBlock.of("Compare"),
                                        ImageBlock.fromUrl("image/png", IMAGE_URL),
                                        ImageBlock.fromBase64("image/jpeg", BASE64))))
                        .get("content");

        assertThat(parts).hasSize(3);
        assertThat(parts.get(0).get("type").asText()).isEqualTo("text");
        assertThat(parts.get(0).get("text").asText()).isEqualTo("Compare");
        assertThat(parts.get(1).get("type").asText()).isEqualTo("image_url");
        assertThat(parts.get(1).at("/image_url/url").asText()).isEqualTo(IMAGE_URL);
        assertThat(parts.get(2).at("/image_url/url").asText())
                .isEqualTo("data:image/jpeg;base64," + BASE64);
    }

    @Test
    @DisplayName("WAV and MP3 audio becomes input_audio with the matching format")
    void testAudioBecomesInputAudio() {
        JsonNode parts =
                wire(ChatMessage.user(
                                List.of(
                                        AudioBlock.fromBase64("audio/wav", BASE64),
                                        AudioBlock.fromBase64("audio/mpeg", BASE64))))
                        .get("content");

        assertThat(parts.get(0).get("type").asText()).isEqualTo("input_audio");
        assertThat(parts.get(0).at("/input_audio/data").asText()).isEqualTo(BASE64);
        assertThat(parts.get(0).at("/input_audio/format").asText()).isEqualTo("wav");
        assertThat(parts.get(1).at("/input_audio/format").asText()).isEqualTo("mp3");
    }

    @Test
    @DisplayName("A base64 document becomes a file part with a data URI and a file name")
    void testDocumentBecomesFilePart() {
        JsonNode parts =
                wire(ChatMessage.user(
                                List.of(
                                        new DocumentBlock(
                                                "application/pdf",
                                                new Base64Source(BASE64),
                                                "report.pdf",
                                                null,
                                                null),
                                        DocumentBlock.fromBase64("application/pdf", BASE64))))
                        .get("content");

        assertThat(parts.get(0).get("type").asText()).isEqualTo("file");
        assertThat(parts.get(0).at("/file/file_data").asText())
                .isEqualTo("data:application/pdf;base64," + BASE64);
        assertThat(parts.get(0).at("/file/filename").asText()).isEqualTo("report.pdf");
        assertThat(parts.get(1).at("/file/filename").asText()).isEqualTo("document");
    }

    @Test
    @DisplayName("Blocks without a Chat Completions content part fail without leaking the source")
    void testUnsupportedUserBlocksFailExplicitly() {
        List<ContentBlock> unsupported =
                List.of(
                        VideoBlock.fromUrl("video/mp4", IMAGE_URL),
                        AudioBlock.fromUrl("audio/wav", IMAGE_URL),
                        AudioBlock.fromBase64("audio/ogg", BASE64),
                        DocumentBlock.fromUrl("application/pdf", IMAGE_URL));
        for (ContentBlock block : unsupported) {
            assertThatThrownBy(
                            () ->
                                    OpenAIChatCompletionsUtils.convertToOpenAIMessage(
                                            ChatMessage.user(List.of(TextBlock.of("hi"), block))))
                    .isInstanceOf(UnsupportedContentBlockException.class)
                    .hasMessageContaining(block.getType() + " block")
                    .hasMessageNotContaining("secret")
                    .hasMessageNotContaining(BASE64);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = MessageRole.class,
            names = {"ASSISTANT", "TOOL"})
    @DisplayName("Media outside user messages fails explicitly")
    void testMediaOutsideUserMessagesFails(MessageRole role) {
        List<DataContentBlock> blocks =
                List.of(TextBlock.of("see"), ImageBlock.fromUrl("image/png", IMAGE_URL));
        ChatMessage message =
                role == MessageRole.TOOL
                        ? ChatMessage.tool(
                                new org.apache.flink.agenticstreams.api.chat.messages
                                        .ToolResultBlock("call-1", blocks, false))
                        : new ChatMessage(role, blocks);

        assertThatThrownBy(() -> OpenAIChatCompletionsUtils.convertToOpenAIMessage(message))
                .isInstanceOf(UnsupportedContentBlockException.class)
                .hasMessageContaining("only user messages can carry media");
    }

    private static ChatCompletionMessage returnedAudio(String content, long expiresAt) {
        return ChatCompletionMessage.builder()
                .content(Optional.ofNullable(content))
                .refusal(Optional.empty())
                .audio(
                        ChatCompletionAudio.builder()
                                .id("audio-1")
                                .data(BASE64)
                                .expiresAt(expiresAt)
                                .transcript("Hello there")
                                .build())
                .build();
    }

    private static AudioBlock audioBlock(ChatMessage message) {
        return (AudioBlock) message.getBlocks().get(message.getBlocks().size() - 1);
    }

    @Test
    @DisplayName("Returned audio becomes an audio block after its transcript")
    void testReturnedAudioBecomesAudioBlock() {
        ChatMessage message =
                OpenAIChatCompletionsUtils.convertFromOpenAIMessage(
                        returnedAudio(null, 1_700_000_000L), "wav");

        assertThat(message.getBlocks()).hasSize(2);
        assertThat(message.getText()).isEqualTo("Hello there");
        AudioBlock audio = audioBlock(message);
        assertThat(audio.getMediaType()).isEqualTo("audio/wav");
        assertThat(((Base64Source) audio.getSource()).getData()).isEqualTo(BASE64);
        assertThat(audio.getMetadata())
                .containsExactly(
                        Map.entry("audio_id", "audio-1"),
                        Map.entry("audio_expires_at", 1_700_000_000L));
    }

    @Test
    @DisplayName("Returned audio without data fails")
    void testReturnedAudioWithoutDataFails() {
        ChatCompletionMessage message =
                ChatCompletionMessage.builder()
                        .content(Optional.empty())
                        .refusal(Optional.empty())
                        .audio(
                                ChatCompletionAudio.builder()
                                        .id("audio-1")
                                        .data("")
                                        .expiresAt(0L)
                                        .transcript("Hello there")
                                        .build())
                        .build();

        assertThatThrownBy(
                        () -> OpenAIChatCompletionsUtils.convertFromOpenAIMessage(message, "wav"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("audio without data");
    }

    @Test
    @DisplayName("Text content is kept and the transcript is not added again")
    void testReturnedAudioKeepsTextContent() {
        ChatMessage message =
                OpenAIChatCompletionsUtils.convertFromOpenAIMessage(
                        returnedAudio("Hi", 1_700_000_000L), "wav");

        assertThat(message.getBlocks()).hasSize(2);
        assertThat(message.getText()).isEqualTo("Hi");
    }

    @Test
    @DisplayName("The media type follows the requested audio format")
    void testReturnedAudioMediaTypeFollowsRequestedFormat() {
        Map<String, String> expected = new HashMap<>();
        expected.put("mp3", "audio/mpeg");
        expected.put("pcm16", "audio/pcm;rate=24000");
        expected.put("flac", "audio/flac");
        expected.put("opus", "audio/opus");
        expected.put("aac", "audio/aac");
        expected.put(null, "application/octet-stream");
        expected.forEach(
                (format, mediaType) ->
                        assertThat(
                                        audioBlock(
                                                        OpenAIChatCompletionsUtils
                                                                .convertFromOpenAIMessage(
                                                                        returnedAudio(null, 0L),
                                                                        format))
                                                .getMediaType())
                                .as(String.valueOf(format))
                                .isEqualTo(mediaType));
    }

    @Test
    @DisplayName("The requested audio format is read from the audio parameter")
    void testRequestedAudioFormat() {
        Map<String, Object> parameters = new HashMap<>();
        assertThat(OpenAIChatCompletionsUtils.requestedAudioFormat(parameters)).isNull();
        assertThat(OpenAIChatCompletionsUtils.requestedAudioFormat(null)).isNull();
        parameters.put("audio", Map.of("voice", "alloy", "format", "mp3"));
        assertThat(OpenAIChatCompletionsUtils.requestedAudioFormat(parameters)).isEqualTo("mp3");
    }

    @Test
    @DisplayName("Returned audio is sent back by its ID until the ID expires")
    void testReturnedAudioIsSentBackByIdUntilItExpires() {
        long later = Instant.now().getEpochSecond() + 3600;
        JsonNode live =
                wire(
                        OpenAIChatCompletionsUtils.convertFromOpenAIMessage(
                                returnedAudio(null, later), "wav"));
        assertThat(live.at("/audio/id").asText()).isEqualTo("audio-1");
        assertThat(live.has("content")).isFalse();

        long earlier = Instant.now().getEpochSecond() - 1;
        JsonNode expired =
                wire(
                        OpenAIChatCompletionsUtils.convertFromOpenAIMessage(
                                returnedAudio(null, earlier), "wav"));
        assertThat(expired.has("audio")).isFalse();
        assertThat(expired.get("content").asText()).isEqualTo("Hello there");

        AudioBlock withoutExpiry =
                new AudioBlock(
                        "audio/wav",
                        new Base64Source(BASE64),
                        null,
                        null,
                        null,
                        Map.of("audio_id", "audio-1"));
        assertThat(
                        wire(ChatMessage.assistant(
                                        List.of(TextBlock.of("Hello there"), withoutExpiry)))
                                .at("/audio/id")
                                .asText())
                .isEqualTo("audio-1");
    }

    @Test
    @DisplayName("Audio outside user messages fails unless an assistant returned it")
    void testOtherAudioOutsideUserMessagesFails() {
        AudioBlock returned =
                audioBlock(
                        OpenAIChatCompletionsUtils.convertFromOpenAIMessage(
                                returnedAudio(null, 0L), "wav"));
        List<ChatMessage> messages =
                List.of(
                        ChatMessage.assistant(List.of(AudioBlock.fromBase64("audio/wav", BASE64))),
                        ChatMessage.tool(
                                new ToolResultBlock(
                                        "call-1", List.<DataContentBlock>of(returned), false)));
        for (ChatMessage message : messages) {
            assertThatThrownBy(() -> OpenAIChatCompletionsUtils.convertToOpenAIMessage(message))
                    .isInstanceOf(UnsupportedContentBlockException.class)
                    .hasMessageContaining("only user messages can carry media");
        }
    }
}
