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
import com.openai.core.JsonValue;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseFunctionCallOutputItem;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseInputFile;
import com.openai.models.responses.ResponseInputFileContent;
import com.openai.models.responses.ResponseInputImage;
import com.openai.models.responses.ResponseInputImageContent;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseInputTextContent;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseOutputMessage;
import com.openai.models.responses.ResponseReasoningItem;
import com.openai.models.responses.Tool;
import org.apache.flink.agenticstreams.api.chat.messages.Base64Source;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DocumentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MediaBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.ReasoningBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agenticstreams.api.chat.messages.UrlSource;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Converts Flink Agents messages and tool definitions to and from OpenAI Responses SDK types. */
final class OpenAIResponsesUtils {
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final ObjectMapper MAPPER = com.openai.core.ObjectMappers.jsonMapper();

    private static final String REASONING_METADATA = "openai_responses";
    private static final String ITEM_ID = "item_id";
    private static final String REFUSAL = "refusal";
    private static final String UNSUPPORTED_MEDIA =
            "the Responses API takes images and documents only";

    private OpenAIResponsesUtils() {}

    static List<ResponseInputItem> convertInputItems(List<ChatMessage> messages) {
        List<ResponseInputItem> items = new ArrayList<>();
        for (ChatMessage message : messages) {
            items.addAll(convertSingleMessage(message));
        }
        return items;
    }

    /**
     * Converts a message to Responses input items. Only user messages and tool results can carry
     * media: images become {@code input_image} and documents {@code input_file}, by URL or Base64
     * data. A tool result's media goes into its {@code function_call_output} as a list output.
     * Audio and video, and media in an assistant message, throw {@link
     * UnsupportedContentBlockException}.
     */
    static List<ResponseInputItem> convertSingleMessage(ChatMessage message) {
        List<ResponseInputItem> items = new ArrayList<>();
        MessageRole role = message.getRole();
        if (role != MessageRole.USER && role != MessageRole.TOOL) {
            requireTextOnly(message);
        }
        String content = message.getText();

        switch (role) {
            case SYSTEM:
                items.add(
                        ResponseInputItem.ofMessage(
                                ResponseInputItem.Message.builder()
                                        .role(ResponseInputItem.Message.Role.SYSTEM)
                                        .addInputTextContent(content)
                                        .build()));
                break;

            case USER:
                items.add(ResponseInputItem.ofMessage(convertUserMessage(message, content)));
                break;

            case ASSISTANT:
                items.addAll(convertAssistantMessage(message));
                break;

            case TOOL:
                items.add(
                        ResponseInputItem.ofFunctionCallOutput(
                                convertToolResult((ToolResultBlock) message.getBlocks().get(0))));
                break;

            default:
                throw new IllegalArgumentException("Unsupported role: " + role);
        }
        return items;
    }

    private static ResponseInputItem.Message convertUserMessage(ChatMessage message, String text) {
        ResponseInputItem.Message.Builder builder =
                ResponseInputItem.Message.builder().role(ResponseInputItem.Message.Role.USER);
        if (message.getBlocks().stream().noneMatch(block -> block instanceof MediaBlock)) {
            // Unchanged for text-only messages: one input_text with the text projection.
            return builder.addInputTextContent(text).build();
        }
        for (ContentBlock block : message.getBlocks()) {
            if (block instanceof TextBlock) {
                builder.addInputTextContent(((TextBlock) block).getText());
            } else if (block instanceof ImageBlock) {
                builder.addContent(
                        ResponseInputImage.builder()
                                .imageUrl(urlOrDataUri((MediaBlock) block))
                                .detail(ResponseInputImage.Detail.AUTO)
                                .build());
            } else if (block instanceof DocumentBlock) {
                builder.addContent(toInputFile((DocumentBlock) block));
            } else {
                throw unsupported(block, UNSUPPORTED_MEDIA);
            }
        }
        return builder.build();
    }

    /**
     * Sends a text-only result as one string, and a result with media as a list in block order. The
     * result's error flag is not sent: a function output has no error field.
     */
    private static ResponseInputItem.FunctionCallOutput convertToolResult(ToolResultBlock result) {
        ResponseInputItem.FunctionCallOutput.Builder builder =
                ResponseInputItem.FunctionCallOutput.builder().callId(result.getCallId());
        if (result.getBlocks().stream().allMatch(block -> block instanceof TextBlock)) {
            return builder.output(result.getText()).build();
        }
        List<ResponseFunctionCallOutputItem> output = new ArrayList<>();
        for (DataContentBlock block : result.getBlocks()) {
            output.add(toOutputItem(block));
        }
        return builder.outputOfResponseFunctionCallOutputItemList(output).build();
    }

    private static ResponseFunctionCallOutputItem toOutputItem(DataContentBlock block) {
        if (block instanceof TextBlock) {
            return ResponseFunctionCallOutputItem.ofInputText(
                    ResponseInputTextContent.builder().text(((TextBlock) block).getText()).build());
        }
        if (block instanceof ImageBlock) {
            return ResponseFunctionCallOutputItem.ofInputImage(
                    ResponseInputImageContent.builder()
                            .imageUrl(urlOrDataUri((MediaBlock) block))
                            .detail(ResponseInputImageContent.Detail.AUTO)
                            .build());
        }
        if (block instanceof DocumentBlock) {
            return ResponseFunctionCallOutputItem.ofInputFile(
                    toInputFileContent(toInputFile((DocumentBlock) block)));
        }
        throw unsupported(block, UNSUPPORTED_MEDIA);
    }

    /** The same fields in the SDK's function-output class. Unset fields stay off the wire. */
    private static ResponseInputFileContent toInputFileContent(ResponseInputFile file) {
        ResponseInputFileContent.Builder content = ResponseInputFileContent.builder();
        file.fileData().ifPresent(content::fileData);
        file.fileUrl().ifPresent(content::fileUrl);
        file.filename().ifPresent(content::filename);
        return content.build();
    }

    private static ResponseInputFile toInputFile(DocumentBlock document) {
        ResponseInputFile.Builder file = ResponseInputFile.builder();
        if (document.getSource() instanceof UrlSource) {
            file.fileUrl(((UrlSource) document.getSource()).getUrl());
            if (document.getName() != null) {
                file.filename(document.getName());
            }
        } else {
            file.fileData(urlOrDataUri(document))
                    .filename(document.getName() != null ? document.getName() : "document");
        }
        return file.build();
    }

    private static String urlOrDataUri(MediaBlock block) {
        if (block.getSource() instanceof UrlSource) {
            return ((UrlSource) block.getSource()).getUrl();
        }
        return "data:"
                + block.getMediaType()
                + ";base64,"
                + ((Base64Source) block.getSource()).getData();
    }

    private static void requireTextOnly(ChatMessage message) {
        for (ContentBlock block : message.getBlocks()) {
            if (block instanceof MediaBlock) {
                throw unsupported(
                        block,
                        "only user messages and tool results can carry media, not "
                                + message.getRole().getValue()
                                + " messages");
            }
        }
    }

    private static UnsupportedContentBlockException unsupported(ContentBlock block, String reason) {
        return UnsupportedContentBlockException.forBlock("OpenAI Responses", block, reason);
    }

    private static List<ResponseInputItem> convertAssistantMessage(ChatMessage message) {
        List<ResponseInputItem> items = new ArrayList<>();
        for (ContentBlock block : message.getBlocks()) {
            if (block instanceof ToolCallBlock) {
                ToolCallBlock call = (ToolCallBlock) block;
                ResponseFunctionToolCall.Builder builder =
                        ResponseFunctionToolCall.builder()
                                .callId(call.getCallId())
                                .name(call.getName())
                                .arguments(serializeArguments(call.getInput()))
                                .status(ResponseFunctionToolCall.Status.COMPLETED);
                Object itemId = call.getMetadata().get(ITEM_ID);
                if (itemId != null) {
                    builder.id(itemId.toString());
                }
                items.add(ResponseInputItem.ofFunctionCall(builder.build()));
            } else if (block instanceof TextBlock) {
                items.add(
                        ResponseInputItem.ofEasyInputMessage(
                                EasyInputMessage.builder()
                                        .role(EasyInputMessage.Role.ASSISTANT)
                                        .content(((TextBlock) block).getText())
                                        .build()));
            } else if (block instanceof ReasoningBlock) {
                Object nativeItem = ((ReasoningBlock) block).getMetadata().get(REASONING_METADATA);
                if (nativeItem != null) {
                    items.add(
                            ResponseInputItem.ofReasoning(
                                    MAPPER.convertValue(nativeItem, ResponseReasoningItem.class)));
                }
            }
        }
        return items;
    }

    static ChatMessage convertResponse(Response response) {
        List<ResponseOutputItem> output = response.outputOrThrow();
        if (output.isEmpty()) {
            throw new IllegalStateException("OpenAI Responses API did not return any output.");
        }

        List<ContentBlock> blocks = new ArrayList<>();
        StringBuilder refusal = new StringBuilder();
        for (ResponseOutputItem item : output) {
            if (item.isMessage()) {
                for (ResponseOutputMessage.Content content : item.asMessage().contentOrThrow()) {
                    if (content.isOutputText()) {
                        blocks.add(new TextBlock(content.asOutputText().textOrThrow()));
                    } else if (content.isRefusal()) {
                        refusal.append(content.asRefusal().refusalOrThrow());
                    }
                }
            } else if (item.isReasoning()) {
                ResponseReasoningItem reasoning = item.asReasoning();
                String text =
                        reasoning.summaryOrThrow().stream()
                                .map(ResponseReasoningItem.Summary::textOrThrow)
                                .collect(Collectors.joining());
                blocks.add(
                        new ReasoningBlock(
                                text.isEmpty() ? null : text,
                                Map.of(
                                        REASONING_METADATA,
                                        MAPPER.convertValue(reasoning, MAP_TYPE))));
            } else if (item.isFunctionCall()) {
                ResponseFunctionToolCall call = item.asFunctionCall();
                Map<String, Object> metadata = new LinkedHashMap<>();
                call.id().ifPresent(id -> metadata.put(ITEM_ID, id));
                blocks.add(
                        new ToolCallBlock(
                                call.callIdOrThrow(),
                                call.nameOrThrow(),
                                parseArguments(call.argumentsOrThrow()),
                                metadata));
            }
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (refusal.length() > 0) {
            metadata.put(REFUSAL, refusal.toString());
        }
        return ChatMessage.assistant(blocks).withMetadata(metadata);
    }

    private static Map<String, Object> parseArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            // Kryo restores maps by adding entries; older versions cannot restore Map.of().
            return new HashMap<>();
        }
        try {
            return MAPPER.readValue(arguments, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to parse tool arguments: " + arguments, e);
        }
    }

    static JsonValue toJsonValue(Object value) {
        if (value instanceof JsonValue) {
            return (JsonValue) value;
        }
        if (value instanceof String
                || value instanceof Number
                || value instanceof Boolean
                || value == null) {
            return JsonValue.from(value);
        }
        return JsonValue.fromJsonNode(MAPPER.valueToTree(value));
    }

    private static String serializeArguments(Map<String, Object> arguments) {
        try {
            return MAPPER.writeValueAsString(arguments);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize tool call arguments.", e);
        }
    }

    static List<Tool> convertTools(
            List<org.apache.flink.agenticstreams.api.tools.Tool> tools, boolean strictMode) {
        List<Tool> responsesTools = new ArrayList<>(tools.size());
        for (org.apache.flink.agenticstreams.api.tools.Tool tool : tools) {
            ToolMetadata metadata = tool.getMetadata();
            FunctionTool.Builder functionBuilder =
                    FunctionTool.builder()
                            .name(metadata.getName())
                            .description(metadata.getDescription());

            String schema = metadata.getInputSchema();
            if (schema != null && !schema.isBlank()) {
                functionBuilder.parameters(parseToolParameters(schema));
            }

            functionBuilder.strict(strictMode);

            responsesTools.add(Tool.ofFunction(functionBuilder.build()));
        }
        return responsesTools;
    }

    private static FunctionTool.Parameters parseToolParameters(String schemaJson) {
        try {
            JsonNode root = MAPPER.readTree(schemaJson);
            if (root == null || !root.isObject()) {
                return FunctionTool.Parameters.builder().build();
            }
            FunctionTool.Parameters.Builder builder = FunctionTool.Parameters.builder();
            root.fields()
                    .forEachRemaining(
                            entry ->
                                    builder.putAdditionalProperty(
                                            entry.getKey(),
                                            JsonValue.fromJsonNode(entry.getValue())));
            return builder.build();
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to parse tool schema JSON.", e);
        }
    }
}
