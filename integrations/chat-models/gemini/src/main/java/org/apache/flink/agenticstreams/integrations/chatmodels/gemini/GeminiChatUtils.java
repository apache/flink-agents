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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.types.Blob;
import com.google.genai.types.Candidate;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionResponsePart;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import org.apache.flink.agenticstreams.api.chat.messages.AudioBlock;
import org.apache.flink.agenticstreams.api.chat.messages.Base64Source;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DocumentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MediaBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MediaSource;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.ReasoningBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agenticstreams.api.chat.messages.UrlSource;
import org.apache.flink.agenticstreams.api.chat.messages.VideoBlock;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

/** Converts Flink Agents messages and tool definitions to and from Gemini SDK types. */
final class GeminiChatUtils {
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String THOUGHT_SIGNATURE = "thought_signature";
    private static final String SYNTHETIC_ID = "synthetic_id";

    /** The media types a tool result can carry, by block kind. */
    private static final Map<Class<? extends MediaBlock>, Set<String>> TOOL_RESULT_MEDIA_TYPES =
            Map.of(
                    ImageBlock.class,
                    Set.of("image/png", "image/jpeg", "image/webp"),
                    DocumentBlock.class,
                    Set.of("application/pdf", "text/plain"));

    private GeminiChatUtils() {}

    static Content extractSystemInstruction(List<ChatMessage> messages) {
        Part[] parts =
                messages.stream()
                        .filter(m -> m.getRole() == MessageRole.SYSTEM)
                        .map(m -> Part.fromText(Optional.ofNullable(m.getText()).orElse("")))
                        .toArray(Part[]::new);
        return parts.length == 0 ? null : Content.fromParts(parts);
    }

    static Part convertToolCallToPart(ToolCallBlock call) {
        FunctionCall.Builder function =
                FunctionCall.builder().name(call.getName()).args(call.getInput());
        if (hasProviderId(call)) {
            function.id(call.getCallId());
        }
        Part.Builder part = Part.builder().functionCall(function.build());
        Object signature = call.getMetadata().get(THOUGHT_SIGNATURE);
        if (signature != null) {
            part.thoughtSignature(Base64.getDecoder().decode(signature.toString()));
        }
        return part.build();
    }

    static ChatMessage convertResponse(GenerateContentResponse response) {
        List<Candidate> candidates = response.candidates().orElseGet(List::of);
        if (candidates.isEmpty()) {
            throw new IllegalStateException(
                    "Gemini response did not contain any candidates (likely safety-blocked or filtered).");
        }
        response.checkFinishReason();
        List<ContentBlock> blocks = new ArrayList<>();
        for (Part part : candidates.get(0).content().flatMap(Content::parts).orElseGet(List::of)) {
            if (part.text().isPresent()) {
                if (part.thought().orElse(false)) {
                    blocks.add(new ReasoningBlock(part.text().get(), signatureMetadata(part)));
                } else {
                    // Gemini can sign a text part too, such as the first one after its thoughts.
                    blocks.add(new TextBlock(part.text().get(), signatureMetadata(part)));
                }
            }
            part.functionCall()
                    .ifPresent(
                            call ->
                                    blocks.add(
                                            convertFunctionCall(
                                                    call, part.thoughtSignature().orElse(null))));
            // Image models mark interim images as thoughts; only the final ones are the answer.
            if (!part.thought().orElse(false)) {
                Map<String, Object> metadata = signatureMetadata(part);
                part.inlineData().ifPresent(blob -> blocks.add(convertInlineData(blob, metadata)));
                part.fileData().ifPresent(file -> blocks.add(convertFileData(file, metadata)));
            }
        }
        return ChatMessage.assistant(blocks);
    }

    /**
     * The part with the block's thought signature, in a model turn. A signature belongs to the turn
     * that Gemini returned it in, so a block reused in a user message is sent without it.
     */
    private static Part withSignature(Part part, ContentBlock block, MessageRole role) {
        Object signature = block.getMetadata().get(THOUGHT_SIGNATURE);
        if (signature == null || role != MessageRole.ASSISTANT) {
            return part;
        }
        return part.toBuilder()
                .thoughtSignature(Base64.getDecoder().decode(signature.toString()))
                .build();
    }

    /** The part's thought signature as block metadata, empty if the part has none. */
    private static Map<String, Object> signatureMetadata(Part part) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        part.thoughtSignature()
                .ifPresent(
                        signature ->
                                metadata.put(
                                        THOUGHT_SIGNATURE,
                                        Base64.getEncoder().encodeToString(signature)));
        return metadata;
    }

    private static MediaBlock convertInlineData(Blob blob, Map<String, Object> metadata) {
        byte[] data = blob.data().orElse(null);
        if (data == null || data.length == 0) {
            throw new IllegalStateException("Gemini returned inline media without data.");
        }
        return newMediaBlock(
                blob.mimeType().orElse(null),
                new Base64Source(Base64.getEncoder().encodeToString(data)),
                metadata);
    }

    private static MediaBlock convertFileData(FileData file, Map<String, Object> metadata) {
        String uri = file.fileUri().orElse(null);
        if (uri == null || uri.isEmpty()) {
            throw new IllegalStateException("Gemini returned file media without a URI.");
        }
        return newMediaBlock(file.mimeType().orElse(null), new UrlSource(uri), metadata);
    }

    /** The media type selects the block; a type that is not image, audio or video is a document. */
    private static MediaBlock newMediaBlock(
            String mediaType, MediaSource source, Map<String, Object> metadata) {
        if (mediaType == null || mediaType.isBlank()) {
            throw new IllegalStateException("Gemini returned media without a MIME type.");
        }
        String essence = essence(mediaType);
        if (essence.startsWith("image/")) {
            return new ImageBlock(mediaType, source, null, null, null, metadata);
        } else if (essence.startsWith("audio/")) {
            return new AudioBlock(mediaType, source, null, null, null, metadata);
        } else if (essence.startsWith("video/")) {
            return new VideoBlock(mediaType, source, null, null, null, metadata);
        }
        return new DocumentBlock(mediaType, source, null, null, null, metadata);
    }

    static ToolCallBlock convertFunctionCall(FunctionCall call, byte[] signature) {
        String id = call.id().orElse(null);
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (id == null || id.isEmpty()) {
            id = UUID.randomUUID().toString();
            metadata.put(SYNTHETIC_ID, true);
        }
        if (signature != null) {
            metadata.put(THOUGHT_SIGNATURE, Base64.getEncoder().encodeToString(signature));
        }
        return new ToolCallBlock(
                id, call.name().orElse(""), call.args().orElseGet(LinkedHashMap::new), metadata);
    }

    static Tool convertTools(List<org.apache.flink.agenticstreams.api.tools.Tool> tools) {
        List<FunctionDeclaration> declarations = new ArrayList<>(tools.size());
        for (org.apache.flink.agenticstreams.api.tools.Tool tool : tools) {
            ToolMetadata metadata = tool.getMetadata();
            FunctionDeclaration.Builder builder =
                    FunctionDeclaration.builder()
                            .name(metadata.getName())
                            .description(metadata.getDescription());

            String schema = metadata.getInputSchema();
            if (schema != null && !schema.isBlank()) {
                builder.parametersJsonSchema(parseSchema(schema));
            }

            declarations.add(builder.build());
        }
        return Tool.builder().functionDeclarations(declarations).build();
    }

    /**
     * Converts a conversation to Gemini {@link Content} turns, omitting system messages (which
     * belong in {@code systemInstruction}) and merging consecutive {@link MessageRole#TOOL}
     * messages into a single {@code user} turn whose {@code parts} hold all {@code
     * functionResponse} entries in order, as required by Gemini's parallel function calling API.
     *
     * <p>A tool result resolves its function name and the ID Gemini supplied against the tool calls
     * that precede it. A call ID is unique only within one request, so the lookup is built while
     * walking the history, the way tool-result truncation builds its own: it holds every call seen
     * so far, and the latest preceding call wins an ID that two turns reuse. A later turn therefore
     * cannot lend its name or ID to a result that came before it, while a result still finds its
     * call across an intervening turn.
     */
    // Package-visible for unit testing of the conversation conversion.
    static List<Content> convertToContents(List<ChatMessage> messages) {
        List<Content> contents = new ArrayList<>();
        List<Part> pendingToolParts = new ArrayList<>();
        // Every tool call so far, by call ID. A result follows its call.
        Map<String, ToolCallBlock> toolCalls = new HashMap<>();
        for (ChatMessage message : messages) {
            if (message.getRole() == MessageRole.SYSTEM) {
                continue;
            }
            if (message.getRole() == MessageRole.TOOL) {
                pendingToolParts.add(convertToolResultToPart(message, toolCalls));
                continue;
            }
            for (ToolCallBlock call : message.getToolCalls()) {
                toolCalls.put(call.getCallId(), call);
            }
            if (!pendingToolParts.isEmpty()) {
                contents.add(
                        Content.builder()
                                .role("user")
                                .parts(new ArrayList<>(pendingToolParts))
                                .build());
                pendingToolParts.clear();
            }
            contents.add(convertToContent(message, toolCalls));
        }
        if (!pendingToolParts.isEmpty()) {
            contents.add(Content.builder().role("user").parts(pendingToolParts).build());
        }
        return contents;
    }

    /**
     * Converts a message to a Gemini turn. Media becomes inline data (Base64) or file data (URL)
     * with the block's media type. A user message, and an assistant message such as an earlier
     * response with generated media, can carry image, audio, video and document blocks. Text and
     * media in an assistant message go back with the thought signature Gemini returned for them. A
     * tool result can carry PNG, JPEG or WebP images and PDF or plain-text documents, which become
     * the parts of its function response, in block order, and its text stays in the response's
     * {@code result}. A tool result carries the ID Gemini supplied for its call, and no ID where
     * the call had none or is not among {@code toolCalls}, the calls that precede it. Other media
     * in a tool result throws {@link UnsupportedContentBlockException}.
     */
    // Package-visible for unit testing of the message conversion.
    static Content convertToContent(ChatMessage message, Map<String, ToolCallBlock> toolCalls) {
        if (message.getRole() == MessageRole.TOOL) {
            return Content.builder()
                    .role("user")
                    .parts(List.of(convertToolResultToPart(message, toolCalls)))
                    .build();
        }
        List<Part> parts = new ArrayList<>();
        for (ContentBlock block : message.getBlocks()) {
            if (block instanceof TextBlock) {
                parts.add(
                        withSignature(
                                Part.fromText(((TextBlock) block).getText()),
                                block,
                                message.getRole()));
            } else if (block instanceof ToolCallBlock) {
                parts.add(convertToolCallToPart((ToolCallBlock) block));
            } else if (block instanceof ReasoningBlock) {
                ReasoningBlock reasoning = (ReasoningBlock) block;
                Object signature = reasoning.getMetadata().get(THOUGHT_SIGNATURE);
                if (signature != null) {
                    Part.Builder part = Part.builder().thought(true).text(reasoning.getText());
                    part.thoughtSignature(Base64.getDecoder().decode(signature.toString()));
                    parts.add(part.build());
                }
            } else if (block instanceof MediaBlock) {
                parts.add(
                        withSignature(
                                convertMedia((MediaBlock) block, Part::fromUri, Part::fromBytes),
                                block,
                                message.getRole()));
            } else {
                throw new IllegalArgumentException("Gemini cannot send block " + block.getType());
            }
        }
        if (parts.isEmpty()) {
            parts.add(Part.fromText(""));
        }
        return Content.builder()
                .role(message.getRole() == MessageRole.ASSISTANT ? "model" : "user")
                .parts(parts)
                .build();
    }

    private static Part convertToolResultToPart(
            ChatMessage message, Map<String, ToolCallBlock> toolCalls) {
        ToolResultBlock result = (ToolResultBlock) message.getBlocks().get(0);
        List<FunctionResponsePart> media = new ArrayList<>();
        for (DataContentBlock block : result.getBlocks()) {
            if (block instanceof MediaBlock) {
                requireToolResultMedia((MediaBlock) block);
                media.add(
                        convertMedia(
                                (MediaBlock) block,
                                FunctionResponsePart::fromUri,
                                FunctionResponsePart::fromBytes));
            } else if (!(block instanceof TextBlock)) {
                throw new IllegalArgumentException(
                        "Gemini cannot send tool result block " + block.getType());
            }
        }
        ToolCallBlock call = toolCalls == null ? null : toolCalls.get(result.getCallId());
        FunctionResponse.Builder response =
                FunctionResponse.builder()
                        .name(resolveToolFunctionName(message, call))
                        .response(Map.of("result", result.getText()))
                        .parts(media);
        if (call != null && hasProviderId(call)) {
            response.id(result.getCallId());
        }
        return Part.builder().functionResponse(response.build()).build();
    }

    /**
     * Throws {@link UnsupportedContentBlockException} for media a tool result cannot carry, before
     * its data is decoded. Media types are compared without parameters.
     */
    private static void requireToolResultMedia(MediaBlock block) {
        if (block instanceof AudioBlock || block instanceof VideoBlock) {
            throw UnsupportedContentBlockException.forBlock(
                    "Gemini",
                    block,
                    "audio and video are accepted in user messages, not in tool results");
        }
        Set<String> accepted = TOOL_RESULT_MEDIA_TYPES.getOrDefault(block.getClass(), Set.of());
        if (!accepted.contains(essence(block.getMediaType()))) {
            throw UnsupportedContentBlockException.forBlock(
                    "Gemini",
                    block,
                    "tool results accept only PNG, JPEG or WebP images and PDF or plain-text"
                            + " documents");
        }
    }

    /** The media type without parameters, lower-cased. */
    private static String essence(String mediaType) {
        return mediaType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Converts a media block the same way in a user message and in a tool result, which take
     * different SDK types: a URL becomes file data, and Base64 data is decoded into inline data.
     * Both carry the block's media type. Malformed Base64 data throws {@link
     * IllegalArgumentException}.
     */
    private static <T> T convertMedia(
            MediaBlock block,
            BiFunction<String, String, T> fromUri,
            BiFunction<byte[], String, T> fromBytes) {
        if (block.getSource() instanceof UrlSource) {
            return fromUri.apply(((UrlSource) block.getSource()).getUrl(), block.getMediaType());
        }
        return fromBytes.apply(
                Base64.getDecoder().decode(((Base64Source) block.getSource()).getData()),
                block.getMediaType());
    }

    /** Whether Gemini supplied the call's ID, rather than it being generated here. */
    private static boolean hasProviderId(ToolCallBlock call) {
        return !Boolean.TRUE.equals(call.getMetadata().get(SYNTHETIC_ID));
    }

    private static String resolveToolFunctionName(ChatMessage message, ToolCallBlock call) {
        Object explicit = message.getMetadata().get("name");
        if (explicit != null) {
            return explicit.toString();
        }
        if (call == null) {
            throw new IllegalArgumentException(
                    "Tool result has no matching tool call name: "
                            + ((ToolResultBlock) message.getBlocks().get(0)).getCallId());
        }
        return call.getName();
    }

    private static Object parseSchema(String schemaJson) {
        try {
            return MAPPER.readValue(schemaJson, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to parse tool schema JSON.", e);
        }
    }
}
