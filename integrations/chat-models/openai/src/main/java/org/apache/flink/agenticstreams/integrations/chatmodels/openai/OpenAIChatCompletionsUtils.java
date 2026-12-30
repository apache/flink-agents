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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.victools.jsonschema.generator.Option;
import com.openai.core.JsonValue;
import com.openai.core.RequestOptions;
import com.openai.core.Timeout;
import com.openai.models.ResponseFormatJsonSchema;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
import com.openai.models.chat.completions.ChatCompletionAudio;
import com.openai.models.chat.completions.ChatCompletionContentPart;
import com.openai.models.chat.completions.ChatCompletionContentPartImage;
import com.openai.models.chat.completions.ChatCompletionContentPartInputAudio;
import com.openai.models.chat.completions.ChatCompletionContentPartText;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageParam;
import com.openai.models.chat.completions.ChatCompletionMessageToolCall;
import com.openai.models.chat.completions.ChatCompletionSystemMessageParam;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.openai.models.chat.completions.ChatCompletionUserMessageParam;
import org.apache.flink.agenticstreams.api.chat.messages.AudioBlock;
import org.apache.flink.agenticstreams.api.chat.messages.Base64Source;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DocumentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MediaBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agenticstreams.api.chat.messages.UrlSource;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.integrations.chatmodels.common.PojoJsonSchemaGenerator;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

import static org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAICompatibleSetupConfiguration.EXTRA_HEADERS;
import static org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAICompatibleSetupConfiguration.EXTRA_QUERY;
import static org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAICompatibleSetupConfiguration.TIMEOUT;

/**
 * Static helpers for converting between Flink Agents {@link ChatMessage} and OpenAI Chat
 * Completions API message types, configuring SDK timeouts, and building the native response format
 * for an output schema. Each connection converts its own tool definitions.
 *
 * <p>Used by both {@code OpenAICompletionsConnection} (OpenAI / OpenAI-compatible providers) and
 * {@code AzureOpenAIChatModelConnection} (Azure OpenAI). Both rely on the same openai-java SDK
 * message types.
 */
final class OpenAIChatCompletionsUtils {

    /** Default timeout in seconds for OpenAI API requests (aligned with Python SDK). */
    static final int DEFAULT_TIMEOUT_SECONDS = 60;

    /** Default max retries for OpenAI API requests (aligned with Python SDK). */
    static final int DEFAULT_MAX_RETRIES = 3;

    private static final ObjectMapper mapper = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /** Block metadata of a returned audio: the ID that refers to it in later turns. */
    static final String AUDIO_ID = "audio_id";

    /** Block metadata of a returned audio: when its ID expires, in Unix seconds. */
    static final String AUDIO_EXPIRES_AT = "audio_expires_at";

    private OpenAIChatCompletionsUtils() {}

    static RequestOptions requestOptions(Map<String, Object> parameters) {
        Object raw = parameters == null ? null : parameters.get(TIMEOUT.getKey());
        if (raw == null) {
            return RequestOptions.none();
        }
        Duration timeout = ResourceConfiguration.parse(TIMEOUT, raw);
        return RequestOptions.builder().timeout(toSdkTimeout(normalizeTimeout(timeout))).build();
    }

    static void applyHttpParameters(
            Map<String, Object> parameters,
            BiConsumer<String, String> addHeader,
            BiConsumer<String, String> addQuery) {
        parameters.remove(TIMEOUT.getKey());
        Map<String, String> headers =
                ResourceConfiguration.parse(
                        EXTRA_HEADERS, parameters.remove(EXTRA_HEADERS.getKey()));
        Map<String, String> query =
                ResourceConfiguration.parse(EXTRA_QUERY, parameters.remove(EXTRA_QUERY.getKey()));
        if (headers != null) {
            headers.forEach(addHeader);
        }
        if (query != null) {
            query.forEach(addQuery);
        }
    }

    static void validateTimeout(Duration duration) {
        if (duration.isNegative() || duration.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException(
                    "timeout: expected a duration from 0 ms to " + Integer.MAX_VALUE + " ms");
        }
    }

    /**
     * Normalize the timeout to the SDK's millisecond precision. Zero disables timeouts. Round
     * positive durations up so that a sub-millisecond timeout still has a deadline.
     */
    static Duration normalizeTimeout(Duration duration) {
        validateTimeout(duration);
        // Preserve the transport's millisecond precision without turning a positive timeout
        // into zero (which disables timeouts). The range check makes this conversion safe.
        long millis = duration.toMillis();
        if (duration.getNano() % 1_000_000 != 0) {
            millis++;
        }
        return Duration.ofMillis(millis);
    }

    /**
     * Configure every SDK timeout component from a connection or request timeout. A zero duration
     * means no timeout in openai-java, so all components must be set explicitly; setting only the
     * request timeout leaves the SDK's default connection timeout in effect.
     */
    static Timeout toSdkTimeout(Duration timeout) {
        return Timeout.builder()
                .connect(timeout)
                .read(timeout)
                .write(timeout)
                .request(timeout)
                .build();
    }

    // Strict mode requires additionalProperties false on every object, so the native schema
    // closes every object it describes. A Map's keys are not known in advance, and a Jackson
    // JsonNode holds any JSON value, which the generator describes as an object. Closed, either
    // admits only {}, so a model held to the schema returns that and the data is lost.
    private static final Option[] NATIVE_SCHEMA_OPTIONS = {
        Option.FORBIDDEN_ADDITIONAL_PROPERTIES_BY_DEFAULT
    };

    private static final List<Class<?>> TYPES_WITHOUT_STRICT_FORM =
            List.of(Map.class, JsonNode.class);

    /**
     * Whether the strict {@code json_schema} response format can state {@code schemaClass}'s
     * contract, which it cannot once the schema reaches a {@code Map} or a {@code JsonNode}.
     */
    static boolean canDescribeNatively(Class<?> schemaClass) {
        return !PojoJsonSchemaGenerator.reachesAny(
                schemaClass, TYPES_WITHOUT_STRICT_FORM, NATIVE_SCHEMA_OPTIONS);
    }

    /**
     * Derives the strict {@code json_schema} response format for a POJO output schema class.
     *
     * <p>The schema comes from the shared generator rather than the SDK's typed {@code
     * responseFormat(Class)} builder, whose schema lists an annotated enum constant by its Java
     * name, a value the response then fails to deserialize from. Strict mode expects every property
     * in the required set and no additional properties, so the schema states both.
     */
    static ResponseFormatJsonSchema toNativeResponseFormat(Class<?> schemaClass) {
        Map<String, JsonValue> schema = new LinkedHashMap<>();
        PojoJsonSchemaGenerator.generateAllRequired(schemaClass, NATIVE_SCHEMA_OPTIONS)
                .fields()
                .forEachRemaining(
                        member ->
                                schema.put(
                                        member.getKey(),
                                        JsonValue.fromJsonNode(member.getValue())));
        return ResponseFormatJsonSchema.builder()
                .jsonSchema(
                        ResponseFormatJsonSchema.JsonSchema.builder()
                                .name("json-schema-from-" + schemaClass.getSimpleName())
                                .schema(
                                        ResponseFormatJsonSchema.JsonSchema.Schema.builder()
                                                .additionalProperties(schema)
                                                .build())
                                .strict(true)
                                .build())
                .build();
    }

    /** Convert a list of Flink Agents ChatMessages to OpenAI ChatCompletionMessageParams. */
    public static List<ChatCompletionMessageParam> convertToOpenAIMessages(
            List<ChatMessage> messages) {
        return messages.stream()
                .map(OpenAIChatCompletionsUtils::convertToOpenAIMessage)
                .collect(Collectors.toList());
    }

    /**
     * Convert a single Flink Agents ChatMessage to an OpenAI ChatCompletionMessageParam.
     *
     * <p>Only user messages can carry media, apart from audio the model returned in an assistant
     * message. That audio is sent back by its ID instead of the message text, as long as the ID has
     * not expired; otherwise only the text, its transcript, is sent. Any other media block outside
     * a user message, or one the Chat Completions API has no content part for, throws {@link
     * UnsupportedContentBlockException}.
     */
    public static ChatCompletionMessageParam convertToOpenAIMessage(ChatMessage message) {
        MessageRole role = message.getRole();
        String content = Optional.ofNullable(message.getText()).orElse("");
        if (role != MessageRole.USER) {
            requireTextOnly(message);
        }

        switch (role) {
            case SYSTEM:
                return ChatCompletionMessageParam.ofSystem(
                        ChatCompletionSystemMessageParam.builder().content(content).build());
            case USER:
                return ChatCompletionMessageParam.ofUser(convertUserMessage(message, content));
            case ASSISTANT:
                ChatCompletionAssistantMessageParam.Builder assistantBuilder =
                        ChatCompletionAssistantMessageParam.builder();
                Optional<String> audioId = liveAudioId(message);
                if (audioId.isPresent()) {
                    assistantBuilder.audio(
                            ChatCompletionAssistantMessageParam.Audio.builder()
                                    .id(audioId.get())
                                    .build());
                } else if (!content.isEmpty()) {
                    assistantBuilder.content(content);
                }
                List<ToolCallBlock> toolCalls = message.getToolCalls();
                if (!toolCalls.isEmpty()) {
                    assistantBuilder.toolCalls(convertAssistantToolCalls(toolCalls));
                }
                Object refusal = message.getMetadata().get("refusal");
                if (refusal instanceof String) {
                    assistantBuilder.refusal((String) refusal);
                }
                return ChatCompletionMessageParam.ofAssistant(assistantBuilder.build());
            case TOOL:
                ChatCompletionToolMessageParam.Builder toolBuilder =
                        ChatCompletionToolMessageParam.builder().content(content);
                ToolResultBlock toolResult = (ToolResultBlock) message.getBlocks().get(0);
                toolBuilder.toolCallId(toolResult.getCallId());
                toolBuilder.content(
                        toolResult.getBlocks().stream()
                                .filter(b -> b instanceof TextBlock)
                                .map(b -> ((TextBlock) b).getText())
                                .collect(Collectors.joining()));
                return ChatCompletionMessageParam.ofTool(toolBuilder.build());
            default:
                throw new IllegalArgumentException("Unsupported role: " + role);
        }
    }

    /**
     * A text-only user message keeps the plain string content, as before; a message with media is
     * sent as content parts in block order.
     */
    private static ChatCompletionUserMessageParam convertUserMessage(
            ChatMessage message, String text) {
        List<ContentBlock> blocks = message.getBlocks();
        if (blocks.stream().noneMatch(block -> block instanceof MediaBlock)) {
            return ChatCompletionUserMessageParam.builder().content(text).build();
        }
        List<ChatCompletionContentPart> parts = new ArrayList<>(blocks.size());
        for (ContentBlock block : blocks) {
            parts.add(toContentPart(block));
        }
        return ChatCompletionUserMessageParam.builder().contentOfArrayOfContentParts(parts).build();
    }

    private static ChatCompletionContentPart toContentPart(ContentBlock block) {
        if (block instanceof TextBlock) {
            return ChatCompletionContentPart.ofText(
                    ChatCompletionContentPartText.builder()
                            .text(((TextBlock) block).getText())
                            .build());
        }
        if (block instanceof ImageBlock) {
            ImageBlock image = (ImageBlock) block;
            String url =
                    image.getSource() instanceof UrlSource
                            ? ((UrlSource) image.getSource()).getUrl()
                            : dataUri(image);
            return ChatCompletionContentPart.ofImageUrl(
                    ChatCompletionContentPartImage.builder()
                            .imageUrl(
                                    ChatCompletionContentPartImage.ImageUrl.builder()
                                            .url(url)
                                            .build())
                            .build());
        }
        if (block instanceof AudioBlock) {
            AudioBlock audio = (AudioBlock) block;
            if (!(audio.getSource() instanceof Base64Source)) {
                throw unsupported(block, "audio input takes base64 data, not a URL");
            }
            ChatCompletionContentPartInputAudio.InputAudio.Format format =
                    audioFormat(audio.getMediaType());
            if (format == null) {
                throw unsupported(block, "audio input takes WAV or MP3 only");
            }
            return ChatCompletionContentPart.ofInputAudio(
                    ChatCompletionContentPartInputAudio.builder()
                            .inputAudio(
                                    ChatCompletionContentPartInputAudio.InputAudio.builder()
                                            .data(((Base64Source) audio.getSource()).getData())
                                            .format(format)
                                            .build())
                            .build());
        }
        if (block instanceof DocumentBlock) {
            DocumentBlock document = (DocumentBlock) block;
            if (!(document.getSource() instanceof Base64Source)) {
                throw unsupported(block, "file input takes base64 data, not a URL");
            }
            // OpenAI accepts PDF documents only; other types are left for the server to reject.
            return ChatCompletionContentPart.ofFile(
                    ChatCompletionContentPart.File.builder()
                            .file(
                                    ChatCompletionContentPart.File.FileObject.builder()
                                            .fileData(dataUri(document))
                                            .filename(
                                                    document.getName() != null
                                                            ? document.getName()
                                                            : "document")
                                            .build())
                            .build());
        }
        throw unsupported(block, "there is no content part for it");
    }

    private static void requireTextOnly(ChatMessage message) {
        List<? extends ContentBlock> blocks =
                message.getRole() == MessageRole.TOOL
                        ? ((ToolResultBlock) message.getBlocks().get(0)).getBlocks()
                        : message.getBlocks();
        for (ContentBlock block : blocks) {
            if (block instanceof MediaBlock
                    && !(message.getRole() == MessageRole.ASSISTANT && isReturnedAudio(block))) {
                throw unsupported(
                        block,
                        "only user messages can carry media, not "
                                + message.getRole().getValue()
                                + " messages");
            }
        }
    }

    /** Whether {@code block} is audio the model returned, which carries its audio ID. */
    private static boolean isReturnedAudio(ContentBlock block) {
        return block instanceof AudioBlock && block.getMetadata().get(AUDIO_ID) instanceof String;
    }

    /** The ID of the first returned audio in {@code message} whose ID has not expired. */
    private static Optional<String> liveAudioId(ChatMessage message) {
        long now = Instant.now().getEpochSecond();
        for (ContentBlock block : message.getBlocks()) {
            if (isReturnedAudio(block)) {
                Object expiresAt = block.getMetadata().get(AUDIO_EXPIRES_AT);
                if (!(expiresAt instanceof Number) || ((Number) expiresAt).longValue() > now) {
                    return Optional.of((String) block.getMetadata().get(AUDIO_ID));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The audio format the request asks for in its {@code audio} parameter, or null. The response
     * audio does not name its format, so the request's is the only record of it.
     */
    static String requestedAudioFormat(Map<String, Object> parameters) {
        Object audio = parameters == null ? null : parameters.get("audio");
        Object format = audio instanceof Map ? ((Map<?, ?>) audio).get("format") : null;
        return format instanceof String ? (String) format : null;
    }

    /** The media type of returned audio in {@code format}. */
    private static String audioMediaType(String format) {
        if (format == null || format.isBlank()) {
            return "application/octet-stream";
        }
        String name = format.trim().toLowerCase(Locale.ROOT);
        switch (name) {
            case "mp3":
                return "audio/mpeg";
            case "pcm16":
                // Raw 16-bit little-endian samples at 24 kHz, without a header.
                return "audio/pcm;rate=24000";
            default:
                return "audio/" + name;
        }
    }

    /** Maps an audio media type onto the formats Chat Completions accepts, or null. */
    private static ChatCompletionContentPartInputAudio.InputAudio.Format audioFormat(
            String mediaType) {
        String essence = mediaType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        switch (essence) {
            case "audio/wav":
            case "audio/wave":
            case "audio/x-wav":
            case "audio/vnd.wave":
                return ChatCompletionContentPartInputAudio.InputAudio.Format.WAV;
            case "audio/mpeg":
            case "audio/mp3":
                return ChatCompletionContentPartInputAudio.InputAudio.Format.MP3;
            default:
                return null;
        }
    }

    private static String dataUri(MediaBlock block) {
        return "data:"
                + block.getMediaType()
                + ";base64,"
                + ((Base64Source) block.getSource()).getData();
    }

    private static UnsupportedContentBlockException unsupported(ContentBlock block, String reason) {
        return UnsupportedContentBlockException.forBlock("OpenAI Chat Completions", block, reason);
    }

    /**
     * Convert an OpenAI {@link ChatCompletionMessage} to a Flink Agents {@link ChatMessage}. {@code
     * message.refusal()} is written as {@code metadata["refusal"]} on the returned ChatMessage when
     * present, preserving prior Java behavior.
     */
    public static ChatMessage convertFromOpenAIMessage(ChatCompletionMessage message) {
        return convertFromOpenAIMessage(message, null);
    }

    /**
     * Convert an OpenAI {@link ChatCompletionMessage} to a Flink Agents {@link ChatMessage}, as
     * {@link #convertFromOpenAIMessage(ChatCompletionMessage)} does.
     *
     * <p>Returned audio becomes an {@link AudioBlock} whose media type follows {@code audioFormat},
     * the format the request asked for. Its ID and expiry are kept in the block metadata under
     * {@value #AUDIO_ID} and {@value #AUDIO_EXPIRES_AT}. When the message has no text content, the
     * audio transcript becomes a {@link TextBlock} before it.
     *
     * @param message the message the model returned
     * @param audioFormat the {@code audio.format} of the request, or null
     */
    static ChatMessage convertFromOpenAIMessage(ChatCompletionMessage message, String audioFormat) {
        List<ContentBlock> blocks = new ArrayList<>();
        Optional<String> content = message.content().filter(text -> !text.isEmpty());
        content.ifPresent(text -> blocks.add(new TextBlock(text)));
        if (message.audio().isPresent()) {
            ChatCompletionAudio audio = message.audio().get();
            if (content.isEmpty()) {
                audio.transcript()
                        .filter(text -> !text.isEmpty())
                        .ifPresent(text -> blocks.add(new TextBlock(text)));
            }
            blocks.add(convertAudio(audio, audioFormat));
        }
        for (ChatCompletionMessageToolCall call : message.toolCalls().orElse(List.of())) {
            if (!call.isFunction()) {
                throw new IllegalArgumentException("Unsupported OpenAI tool call type");
            }
            ChatCompletionMessageFunctionToolCall functionCall = call.asFunction();
            ChatCompletionMessageFunctionToolCall.Function function =
                    functionCall.functionOrThrow();
            blocks.add(
                    new ToolCallBlock(
                            functionCall.idOrThrow(),
                            function.nameOrThrow(),
                            parseArguments(function.argumentsOrThrow())));
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        message.refusal().ifPresent(refusal -> metadata.put("refusal", refusal));
        return ChatMessage.assistant(blocks).withMetadata(metadata);
    }

    private static AudioBlock convertAudio(ChatCompletionAudio audio, String format) {
        String data = audio.data().orElse("");
        if (data.isEmpty()) {
            throw new IllegalStateException("OpenAI returned audio without data.");
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        audio.id().ifPresent(id -> metadata.put(AUDIO_ID, id));
        audio.expiresAt().ifPresent(expiresAt -> metadata.put(AUDIO_EXPIRES_AT, expiresAt));
        return new AudioBlock(
                audioMediaType(format), new Base64Source(data), null, null, null, metadata);
    }

    private static List<ChatCompletionMessageToolCall> convertAssistantToolCalls(
            List<ToolCallBlock> calls) {
        List<ChatCompletionMessageToolCall> result = new ArrayList<>();
        for (ToolCallBlock call : calls) {
            result.add(
                    ChatCompletionMessageToolCall.ofFunction(
                            ChatCompletionMessageFunctionToolCall.builder()
                                    .id(call.getCallId())
                                    .function(
                                            ChatCompletionMessageFunctionToolCall.Function.builder()
                                                    .name(call.getName())
                                                    .arguments(serializeArguments(call.getInput()))
                                                    .build())
                                    .type(JsonValue.from("function"))
                                    .build()));
        }
        return result;
    }

    private static Map<String, Object> parseArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            // Kryo restores maps by adding entries; older versions cannot restore Map.of().
            return new HashMap<>();
        }
        try {
            return mapper.readValue(arguments, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to parse tool arguments: " + arguments, e);
        }
    }

    private static String serializeArguments(Map<String, Object> arguments) {
        try {
            return mapper.writeValueAsString(arguments);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize tool call arguments.", e);
        }
    }
}
