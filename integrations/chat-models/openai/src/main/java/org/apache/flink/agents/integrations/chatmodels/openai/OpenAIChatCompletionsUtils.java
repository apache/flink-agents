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
package org.apache.flink.agents.integrations.chatmodels.openai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.victools.jsonschema.generator.Option;
import com.openai.core.JsonValue;
import com.openai.core.Timeout;
import com.openai.models.ResponseFormatJsonSchema;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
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
import org.apache.flink.agents.api.chat.messages.AudioBlock;
import org.apache.flink.agents.api.chat.messages.Base64Source;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ContentBlock;
import org.apache.flink.agents.api.chat.messages.DocumentBlock;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MediaBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.agents.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agents.api.chat.messages.UrlSource;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.integrations.chatmodels.common.PojoJsonSchemaGenerator;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Static helpers for converting between Flink Agents {@link ChatMessage} and OpenAI Chat
 * Completions API message types, plus shared parsing/validation of common connection arguments
 * ({@code timeout}, {@code max_retries}) and the native response format for an output schema. No
 * tool-definition conversion — that stays per-connection.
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

    private OpenAIChatCompletionsUtils() {}

    /**
     * Resolve a resource duration timeout argument and normalize it to the SDK's millisecond
     * precision. Zero disables timeouts; positive durations are rounded up to avoid becoming zero.
     */
    static Duration parseTimeout(ResourceDescriptor descriptor) {
        Duration duration =
                descriptor.getDurationArgument(
                        "timeout", Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS));
        return normalizeTimeout(duration);
    }

    static Duration normalizeTimeout(Duration duration) {
        if (duration.isNegative() || duration.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException(
                    "timeout must be between Duration.ZERO and "
                            + "Duration.ofMillis(Integer.MAX_VALUE)");
        }
        // Preserve the transport's millisecond precision without turning a positive timeout
        // into zero (which disables timeouts). The range check makes this conversion safe.
        long millis = duration.toMillis();
        if (duration.getNano() % 1_000_000 != 0) {
            millis++;
        }
        return Duration.ofMillis(millis);
    }

    /**
     * Configure every SDK timeout component from the connection timeout. A zero duration means no
     * timeout in openai-java, so all components must be set explicitly; setting only the request
     * timeout leaves the SDK's default connection timeout in effect.
     */
    static Timeout toSdkTimeout(Duration timeout) {
        return Timeout.builder()
                .connect(timeout)
                .read(timeout)
                .write(timeout)
                .request(timeout)
                .build();
    }

    /**
     * Resolve and validate the {@code max_retries} argument. Requires an exact non-negative integer
     * within int range, matching Python-side validation (pydantic rejects fractional values for int
     * fields).
     */
    static int parseMaxRetries(ResourceDescriptor descriptor) {
        Number raw = descriptor.getArgument("max_retries");
        if (raw == null) {
            return DEFAULT_MAX_RETRIES;
        }
        BigDecimal value = toBigDecimal(raw, "max_retries");
        try {
            BigInteger retries = value.toBigIntegerExact();
            if (retries.signum() < 0
                    || retries.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
                throw new IllegalArgumentException("max_retries must be a non-negative integer");
            }
            return retries.intValueExact();
        } catch (ArithmeticException e) {
            // Do not chain the conversion failure: its message can contain the value.
            throw new IllegalArgumentException("max_retries must be a non-negative integer");
        }
    }

    private static BigDecimal toBigDecimal(Number raw, String argumentName) {
        if ((raw instanceof Double || raw instanceof Float)
                && !Double.isFinite(raw.doubleValue())) {
            throw new IllegalArgumentException(argumentName + " must be finite");
        }
        try {
            return new BigDecimal(raw.toString());
        } catch (NumberFormatException e) {
            // Do not chain the conversion failure: its message can contain the value.
            throw new IllegalArgumentException(argumentName + " must be a finite number");
        }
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
     * <p>Only user messages can carry media; a media block in any other role, or one the Chat
     * Completions API has no content part for, throws {@link UnsupportedContentBlockException}.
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
                if (!content.isEmpty()) {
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
            if (block instanceof MediaBlock) {
                throw unsupported(
                        block,
                        "only user messages can carry media, not "
                                + message.getRole().getValue()
                                + " messages");
            }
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
        List<ContentBlock> blocks = new ArrayList<>();
        message.content()
                .filter(text -> !text.isEmpty())
                .ifPresent(text -> blocks.add(new TextBlock(text)));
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
            return Map.of();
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
