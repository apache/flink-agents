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

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.victools.jsonschema.generator.Option;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.ReasoningBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.utils.StringValidationUtils;
import org.apache.flink.agenticstreams.integrations.chatmodels.common.PojoJsonSchemaGenerator;
import org.apache.flink.annotation.VisibleForTesting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.API_KEY;
import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.API_VERSION;
import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.IAM_URL;
import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.MAX_RETRIES;
import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.PROJECT_ID;
import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.REQUEST_TIMEOUT;
import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.SPACE_ID;
import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.TOKEN;
import static org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxConnectionConfiguration.URL;

/**
 * Chat model connection for the IBM watsonx.ai text chat REST API.
 *
 * <p>Direct callers of {@code chat} must supply a flat map of valid parameters including {@code
 * model}. Use {@link WatsonxChatModelSetup} for type conversion and range checks.
 */
public class WatsonxChatModelConnection extends BaseChatModelConnection {

    private static final Logger LOG = LoggerFactory.getLogger(WatsonxChatModelConnection.class);

    private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(408, 429, 500, 502, 503, 504);

    private static final Set<String> CONTROL_PARAMS =
            Set.of("model", "tool_choice", "tool_choice_option", "extract_reasoning");
    private static final Set<String> RESERVED_PARAMS = Set.of("model_id", "project_id", "space_id");

    private static final Pattern[] REASONING_PATTERNS = {
        Pattern.compile("<think>(.*?)</think>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE),
        Pattern.compile("<analysis>(.*?)</analysis>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE),
        Pattern.compile("<reasoning>(.*?)</reasoning>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE),
        Pattern.compile(
                "```(?:think|reasoning|thought)\\s*\\n(.*?)\\n```",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE),
        Pattern.compile(
                "(?:^|\\n)Reasoning:\\s*(.*?)(?:\\n{2,}|$)",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE),
    };

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ObjectMapper LENIENT_MAPPER =
            JsonMapper.builder()
                    .enable(JsonReadFeature.ALLOW_SINGLE_QUOTES)
                    .enable(JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES)
                    .build();

    private final String url;
    private final String apiKey;
    private final String staticToken;
    private final String projectId;
    private final String spaceId;
    private final String apiVersion;
    private final String iamUrl;
    private final Duration requestTimeout;
    private final int maxRetries;

    private final HttpClient httpClient;

    private transient String cachedIamToken;
    private transient long iamTokenExpirationEpochSec;

    public WatsonxChatModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(descriptor, resourceContext, System::getenv);
    }

    @VisibleForTesting
    WatsonxChatModelConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            Function<String, String> environmentLookup) {
        super(descriptor, resourceContext);

        WatsonxConnectionConfiguration configuration =
                WatsonxConnectionConfiguration.fromArguments(
                        descriptor.getInitialArguments(), environmentLookup);
        this.url = configuration.get(URL);
        this.apiKey = configuration.get(API_KEY);
        this.staticToken = configuration.get(TOKEN);
        this.projectId = configuration.get(PROJECT_ID);
        this.spaceId = configuration.get(SPACE_ID);
        this.apiVersion = configuration.get(API_VERSION);
        this.iamUrl = configuration.get(IAM_URL);
        this.requestTimeout = configuration.get(REQUEST_TIMEOUT);
        this.maxRetries = configuration.get(MAX_RETRIES);
        this.httpClient = HttpClient.newBuilder().connectTimeout(requestTimeout).build();
    }

    /**
     * Answers {@link NativeStructuredOutputSupport#NATIVE_RECOMMENDED} whenever the request can
     * carry the schema, whatever the model.
     *
     * <p>Capability is deliberately independent of the model. The constraint is applied by the
     * serving runtime, through vLLM guided decoding, rather than by a per-model capability. IBM
     * states that chat API support requires the vLLM runtime, on its pages about inferencing
     * <i>custom</i> foundation models; it does not state in so many words that its own provided
     * models are served the same way. That last step rests instead on the chat request body
     * exposing vLLM's guided-decoding parameters verbatim.
     *
     * <p>There is no allowlist because IBM publishes no per-model structured-output signal to key
     * on: the foundation-model comparison table has columns for chat and tool interaction and none
     * for structured output, and the model-specs API exposes no such flag. A list written here
     * would encode a gate nobody documents and would report not-capable for models that do work.
     *
     * <p>An unrecognized model is therefore not reported {@code FEASIBLE}, as it is on a connection
     * that classifies by name: capability is a property of the endpoint rather than of the model,
     * so there is no unknown model to degrade for.
     */
    @Override
    protected NativeStructuredOutputSupport supportsNativeStructuredOutput(
            Object outputSchema, List<Tool> tools, Map<String, Object> modelParams) {
        return canApplyNativeStructuredOutput(outputSchema, tools, modelParams)
                ? NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                : NativeStructuredOutputSupport.INFEASIBLE;
    }

    /**
     * Whether {@code outputSchema} is a form this connection could translate into a native {@code
     * response_format}, the effective model's capability aside.
     *
     * <p>Only a POJO {@link Class} has a native translation here; a {@code RowTypeInfo} wrapped in
     * {@code OutputSchema}, or any other form, has none and keeps the prompt-engineering fallback.
     * Since this connection's capability does not depend on the model, the schema form is the whole
     * of what it can report infeasible.
     *
     * <p>A {@code true} answer is about the schema form alone, and is not a promise that a payload
     * gets built. A caller-supplied {@code response_format} is deliberately not a condition here,
     * and the native branch answers that conflict by raising rather than by skipping, so a request
     * the structured-output query reports feasible can still be met with an exception. Reporting
     * the conflict infeasible instead would turn a documented error into a silently unconstrained
     * request.
     *
     * <p>Neither the tools nor the parameters are read; this connection sends a native schema
     * alongside bound tools.
     *
     * @param outputSchema the schema the request would carry, or null for an unconstrained request
     * @param tools not read; bound tools do not stop this connection sending a native schema
     * @param modelParams not read
     * @return true if {@code outputSchema} is a POJO {@link Class}; a caller-supplied {@code
     *     response_format} does not make it false, and the native branch raises on that conflict
     */
    private boolean canApplyNativeStructuredOutput(
            Object outputSchema, List<Tool> tools, Map<String, Object> modelParams) {
        return outputSchema instanceof Class;
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
        return chat(messages, tools, modelParams, null);
    }

    /**
     * Translates {@code outputSchema} into watsonx.ai's native {@code response_format} field when
     * it is a POJO {@link Class}. Any other schema form — notably a {@code RowTypeInfo} wrapped in
     * {@code OutputSchema} — has no native translation here and leaves the request unconstrained,
     * so that the prompt-engineering fallback still governs the response.
     */
    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        // Media blocks are not sent yet; fail rather than drop them (#1059).
        UnsupportedContentBlockException.rejectMedia("IBM watsonx.ai", messages);
        StringValidationUtils.requireNonBlank(
                modelParams == null ? null : modelParams.get("model"), "model");
        return doChat(messages, tools, modelParams, outputSchema);
    }

    private ChatResult doChat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        try {
            final String modelName = (String) modelParams.get("model");
            final boolean extractReasoning =
                    Boolean.TRUE.equals(modelParams.get("extract_reasoning"));
            final ObjectNode payload = buildPayload(messages, tools, modelParams, outputSchema);
            if (projectId != null) {
                payload.put("project_id", projectId);
            } else {
                payload.put("space_id", spaceId);
            }

            final String requestBody = MAPPER.writeValueAsString(payload);
            String bearerToken = getBearerToken();
            HttpResponse<String> response =
                    sendWithRetry(buildChatRequest(requestBody, bearerToken));
            if ((response.statusCode() == 401 || response.statusCode() == 403) && apiKey != null) {
                LOG.warn(
                        "watsonx.ai returned status {}; refreshing the cached IAM token and"
                                + " retrying once",
                        response.statusCode());
                invalidateCachedIamToken(bearerToken);
                bearerToken = getBearerToken();
                response = sendWithRetry(buildChatRequest(requestBody, bearerToken));
            }
            if (response.statusCode() / 100 != 2) {
                throw new RuntimeException(
                        String.format(
                                "watsonx.ai chat request failed with status %d: %s",
                                response.statusCode(), response.body()));
            }

            ChatResult result = parseResponse(MAPPER.readTree(response.body()), modelName);
            if (extractReasoning) {
                String[] parts = extractReasoning(result.getText());
                if (!parts[0].equals(result.getText())) {
                    List<ContentBlock> blocks = new java.util.ArrayList<>();
                    if (parts[1] != null) {
                        blocks.add(new ReasoningBlock(parts[1]));
                    }
                    if (!parts[0].isEmpty()) {
                        blocks.add(new TextBlock(parts[0]));
                    }
                    blocks.addAll(result.getToolCalls());
                    return new ChatResult(
                            result.getMessage().withBlocks(blocks),
                            result.getModel(),
                            result.getResponseId(),
                            result.getUsage(),
                            result.getFinishReason(),
                            result.getMetadata());
                }
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while calling watsonx.ai.", e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private HttpRequest buildChatRequest(String requestBody, String bearerToken) {
        return HttpRequest.newBuilder()
                .uri(URI.create(url + "/ml/v1/text/chat?version=" + apiVersion))
                .timeout(requestTimeout)
                .header("Authorization", "Bearer " + bearerToken)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();
    }

    /**
     * Sends the request, retrying HTTP 408, 429, 500, 502, 503, and 504 responses and I/O errors up
     * to {@code max_retries} times with capped exponential backoff, honoring {@code Retry-After}.
     */
    private HttpResponse<String> sendWithRetry(HttpRequest request)
            throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            try {
                final HttpResponse<String> response =
                        httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (attempt >= maxRetries || !isRetryableStatus(response.statusCode())) {
                    return response;
                }
                final long delayMillis =
                        retryDelayMillis(
                                attempt, response.headers().firstValue("Retry-After").orElse(null));
                LOG.warn(
                        "watsonx.ai request to {} returned status {}; retry {}/{} in {} ms",
                        request.uri().getPath(),
                        response.statusCode(),
                        attempt + 1,
                        maxRetries,
                        delayMillis);
                Thread.sleep(delayMillis);
            } catch (IOException e) {
                if (attempt >= maxRetries) {
                    throw e;
                }
                final long delayMillis = retryDelayMillis(attempt, null);
                LOG.warn(
                        "watsonx.ai request to {} failed ({}); retry {}/{} in {} ms",
                        request.uri().getPath(),
                        e.toString(),
                        attempt + 1,
                        maxRetries,
                        delayMillis);
                Thread.sleep(delayMillis);
            }
        }
    }

    @VisibleForTesting
    static boolean isRetryableStatus(int status) {
        return RETRYABLE_STATUS_CODES.contains(status);
    }

    @VisibleForTesting
    static long retryDelayMillis(int attempt, String retryAfterHeader) {
        long backoffMillis = Math.min(1000L << attempt, 10_000L);
        if (retryAfterHeader != null) {
            try {
                long retryAfterMillis =
                        Math.min(Long.parseLong(retryAfterHeader.trim()) * 1000L, 30_000L);
                backoffMillis = Math.max(backoffMillis, retryAfterMillis);
            } catch (NumberFormatException ignored) {
                // Retry-After may be an HTTP date; fall back to exponential backoff.
            }
        }
        return backoffMillis;
    }

    @VisibleForTesting
    static String[] extractReasoning(String content) {
        if (content == null || content.isEmpty()) {
            return new String[] {"", null};
        }
        final List<String> reasoningChunks = new ArrayList<>();
        String cleaned = content;
        for (Pattern pattern : REASONING_PATTERNS) {
            final Matcher matcher = pattern.matcher(cleaned);
            final StringBuilder rest = new StringBuilder();
            boolean found = false;
            int position = 0;
            while (matcher.find()) {
                final String chunk = stripUnicodeWhitespace(matcher.group(1));
                if (!chunk.isEmpty()) {
                    reasoningChunks.add(chunk);
                }
                rest.append(cleaned, position, matcher.start());
                position = matcher.end();
                found = true;
            }
            if (found) {
                rest.append(cleaned, position, cleaned.length());
                cleaned = rest.toString();
            }
        }
        if (reasoningChunks.isEmpty()) {
            return new String[] {cleaned, null};
        }
        final String reasoning = String.join("\n\n", reasoningChunks);
        cleaned =
                stripUnicodeWhitespace(
                        cleaned.replaceAll("\\n{3,}", "\n\n").replaceAll(" {2,}", " "));
        return new String[] {cleaned, reasoning};
    }

    /** Strips leading and trailing Unicode whitespace, as Python's {@code str.strip()} does. */
    private static String stripUnicodeWhitespace(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isUnicodeWhitespace(text.charAt(start))) {
            start++;
        }
        while (end > start && isUnicodeWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isUnicodeWhitespace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u0085';
    }

    @VisibleForTesting
    ObjectNode buildPayload(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        final ObjectNode payload = MAPPER.createObjectNode();
        final String modelName = (String) modelParams.get("model");
        payload.put("model_id", modelName);
        payload.set("messages", convertMessages(messages));

        if (tools != null && !tools.isEmpty()) {
            payload.set("tools", convertTools(tools));
        }
        final Object toolChoice = modelParams.get("tool_choice");
        if (toolChoice != null) {
            payload.set("tool_choice", MAPPER.valueToTree(toolChoice));
        }
        final Object toolChoiceOption = modelParams.get("tool_choice_option");
        if (toolChoiceOption != null) {
            payload.put("tool_choice_option", toolChoiceOption.toString());
        }

        // Native structured output applies only for a POJO Class schema; any other schema form,
        // such as a RowTypeInfo wrapped in OutputSchema, keeps the prompt-engineering fallback.
        // The derived schema is a request field of its own rather than a sampling option, so it is
        // written at the payload root. When no native translation applies the key stays absent
        // rather than being written as a null, which would still be a present field on the wire.
        //
        // The feasibility check is asked rather than restated, so a caller asking the same question
        // gets the answer this branch acts on.
        if (canApplyNativeStructuredOutput(outputSchema, tools, modelParams)) {
            if (modelParams.get("response_format") != null) {
                throw new IllegalArgumentException(
                        "The "
                                + ((Class<?>) outputSchema).getSimpleName()
                                + " output schema is sent as response_format, so response_format"
                                + " must not also be set in the model parameters. Remove that value,"
                                + " or omit the output schema to set response_format directly.");
            }
            payload.set("response_format", toNativeResponseFormat((Class<?>) outputSchema));
        }

        checkRequestParameters(modelParams);
        for (Map.Entry<String, Object> entry : modelParams.entrySet()) {
            if (!CONTROL_PARAMS.contains(entry.getKey()) && entry.getValue() != null) {
                payload.set(entry.getKey(), MAPPER.valueToTree(entry.getValue()));
            }
        }
        return payload;
    }

    static void checkRequestParameters(Map<String, Object> parameters) {
        for (String key : RESERVED_PARAMS) {
            if (parameters.containsKey(key)) {
                throw new IllegalArgumentException("Model parameters must not contain " + key);
            }
        }
    }

    // Derives the response_format value watsonx.ai expects from a POJO class. The schema inside it
    // comes from the shared generator with one option added:
    //
    //   - MAP_VALUES_AS_ADDITIONAL_PROPERTIES gives a Map its value schema. Without it the map
    //     admits any value, and a response that satisfies the schema can still fail to deserialize
    //     into the declared value type at the caller.
    //
    // This connection returns the content as a string and never deserializes into the schema
    // class, so a property or enum constant the schema states under a name Jackson does not read
    // produces a response that satisfies the schema and still fails to read back, at the caller
    // rather than here.
    //
    // Two settings are deliberately absent:
    //
    //   - FORBIDDEN_ADDITIONAL_PROPERTIES_BY_DEFAULT is omitted for cross-language parity:
    //     pydantic's plain schema does not emit additionalProperties: false, so emitting it on the
    //     Java side alone would make the two documents disagree. The endpoint does not require it,
    //     whether or not strict is set.
    //   - DEFINITION_FOR_MAIN_SCHEMA is left off, which is victools' default. Turning it on only
    //     moves the document root into $defs and makes the root a $ref, and nothing establishes
    //     that watsonx benefits from either shape, so there is no reason to deviate. It does not
    //     gate recursion: a self-referential type generates either way, as {"child": {"$ref": "#"}}
    //     with the option off, and any type used twice is extracted into $defs regardless. A
    //     recursive POJO reaches the provider unguarded either way, and this setting cannot
    //     change that.
    private static ObjectNode toNativeResponseFormat(Class<?> schemaClass) {
        final ObjectNode responseFormat = MAPPER.createObjectNode();
        responseFormat.put("type", "json_schema");
        final ObjectNode jsonSchema = responseFormat.putObject("json_schema");
        jsonSchema.put("name", schemaClass.getSimpleName());
        jsonSchema.set(
                "schema",
                PojoJsonSchemaGenerator.generate(
                        schemaClass, Option.MAP_VALUES_AS_ADDITIONAL_PROPERTIES));
        jsonSchema.put("strict", true);
        return responseFormat;
    }

    /**
     * Converts framework chat messages to the watsonx.ai (OpenAI-compatible) message format.
     *
     * <ul>
     *   <li>SYSTEM/USER messages carry {@code role} and {@code content}.
     *   <li>ASSISTANT messages may carry {@code tool_calls} with JSON string arguments.
     *   <li>TOOL messages carry {@code tool_call_id} referencing {@link
     *       ToolResultBlock#getCallId()}.
     * </ul>
     */
    @VisibleForTesting
    static ArrayNode convertMessages(List<ChatMessage> messages) {
        final ArrayNode result = MAPPER.createArrayNode();
        for (ChatMessage message : messages) {
            final ObjectNode node = MAPPER.createObjectNode();
            final MessageRole role = message.getRole();
            for (org.apache.flink.agenticstreams.api.chat.messages.ContentBlock block :
                    message.getBlocks()) {
                if (block instanceof org.apache.flink.agenticstreams.api.chat.messages.MediaBlock) {
                    throw new IllegalArgumentException(
                            "watsonx cannot send block " + block.getType());
                }
            }
            switch (role) {
                case SYSTEM:
                case USER:
                    node.put("role", role.name().toLowerCase());
                    node.put("content", message.getText());
                    break;
                case ASSISTANT:
                    node.put("role", "assistant");
                    if (message.getText() != null && !message.getText().isEmpty()) {
                        node.put("content", message.getText());
                    }
                    final List<ToolCallBlock> toolCalls = message.getToolCalls();
                    if (!toolCalls.isEmpty()) {
                        node.set("tool_calls", convertToolCalls(toolCalls));
                    }
                    break;
                case TOOL:
                    ToolResultBlock toolResult = (ToolResultBlock) message.getBlocks().get(0);
                    node.put("role", "tool");
                    node.put(
                            "content",
                            toolResult.getBlocks().stream()
                                    .map(
                                            block -> {
                                                if (!(block instanceof TextBlock)) {
                                                    throw new IllegalArgumentException(
                                                            "watsonx cannot send tool result block "
                                                                    + block.getType());
                                                }
                                                return ((TextBlock) block).getText();
                                            })
                                    .collect(Collectors.joining()));
                    node.put("tool_call_id", toolResult.getCallId());
                    break;
                default:
                    throw new IllegalArgumentException("Unsupported role: " + role);
            }
            result.add(node);
        }
        return result;
    }

    private static ArrayNode convertToolCalls(List<ToolCallBlock> calls) {
        ArrayNode result = MAPPER.createArrayNode();
        for (ToolCallBlock call : calls) {
            ObjectNode node = result.addObject();
            node.put("id", call.getCallId());
            node.put("type", "function");
            ObjectNode function = node.putObject("function");
            function.put("name", call.getName());
            try {
                function.put("arguments", MAPPER.writeValueAsString(call.getInput()));
            } catch (Exception e) {
                throw new IllegalArgumentException("Cannot serialize tool arguments", e);
            }
        }
        return result;
    }

    @VisibleForTesting
    static ArrayNode convertTools(List<Tool> tools) {
        final ArrayNode result = MAPPER.createArrayNode();
        try {
            for (Tool tool : tools) {
                final ObjectNode node = MAPPER.createObjectNode();
                node.put("type", "function");
                final ObjectNode functionNode = node.putObject("function");
                functionNode.put("name", tool.getName());
                functionNode.put("description", tool.getDescription());
                functionNode.set(
                        "parameters", MAPPER.readTree(tool.getMetadata().getInputSchema()));
                result.add(node);
            }
            return result;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Parses the watsonx.ai chat response. When the provider reports a finish reason it is carried
     * verbatim in {@link ChatResult#getFinishReason()}, including values outside the documented
     * set, and is null when the provider reports none.
     */
    @VisibleForTesting
    static ChatResult parseResponse(JsonNode response, String modelName) {
        final JsonNode choice = response.required("choices").get(0);
        final JsonNode responseMessage = choice.required("message");

        final JsonNode finishReasonNode = choice.get("finish_reason");
        String finishReason = null;
        if (finishReasonNode != null && !finishReasonNode.isNull()) {
            finishReason = finishReasonNode.asText();
            if (!"stop".equals(finishReason) && !"tool_calls".equals(finishReason)) {
                LOG.warn(
                        "watsonx.ai chat for model {} finished with reason '{}'; the response"
                                + " may be truncated or incomplete",
                        modelName,
                        finishReason);
            }
        }

        final JsonNode contentNode = responseMessage.get("content");
        final String content =
                contentNode != null && !contentNode.isNull() ? contentNode.asText() : "";
        List<ContentBlock> blocks = new java.util.ArrayList<>();
        if (!content.isEmpty()) {
            blocks.add(new TextBlock(content));
        }
        JsonNode calls = responseMessage.get("tool_calls");
        if (calls != null && calls.isArray()) {
            for (JsonNode call : calls) {
                JsonNode function = call.required("function");
                blocks.add(
                        new ToolCallBlock(
                                call.required("id").asText(),
                                function.required("name").asText(),
                                parseToolArguments(function.get("arguments"))));
            }
        }
        JsonNode usage = response.get("usage");
        return new ChatResult(
                ChatMessage.assistant(blocks),
                modelName,
                response.hasNonNull("id") ? response.get("id").asText() : null,
                usage == null || usage.isNull()
                        ? null
                        : new TokenUsage(
                                usage.hasNonNull("prompt_tokens")
                                        ? usage.get("prompt_tokens").longValue()
                                        : null,
                                usage.hasNonNull("completion_tokens")
                                        ? usage.get("completion_tokens").longValue()
                                        : null),
                finishReason,
                null);
    }

    /**
     * Parses model-emitted tool call arguments into a map, which is the format the framework's tool
     * execution expects.
     *
     * <p>Models do not always return arguments as a clean JSON object string: some double-encode
     * the JSON, and some (notably smaller models) emit single-quoted or unquoted pseudo-JSON. This
     * method tolerates those variants and throws a descriptive error (including the raw value) when
     * the arguments cannot be interpreted as an object.
     */
    @VisibleForTesting
    static Map<String, Object> parseToolArguments(JsonNode argumentsNode) {
        if (argumentsNode == null || argumentsNode.isNull()) {
            // Kryo restores maps by adding entries; older versions cannot restore Map.of().
            return new HashMap<>();
        }
        if (argumentsNode.isObject()) {
            return MAPPER.convertValue(argumentsNode, new TypeReference<Map<String, Object>>() {});
        }
        if (argumentsNode.isTextual()) {
            String text = argumentsNode.asText().trim();
            if (text.isEmpty()) {
                return new HashMap<>();
            }
            // Unwrap up to a few levels of string-encoding ("{\"a\": 1}" or "\"{\\\"a\\\": 1}\"").
            for (int i = 0; i < 3; i++) {
                final JsonNode parsed;
                try {
                    parsed = LENIENT_MAPPER.readTree(text);
                } catch (Exception e) {
                    break;
                }
                if (parsed.isObject()) {
                    return MAPPER.convertValue(parsed, new TypeReference<Map<String, Object>>() {});
                }
                if (parsed.isTextual()) {
                    text = parsed.asText().trim();
                    continue;
                }
                break;
            }
        }
        throw new RuntimeException(
                "Failed to parse tool call arguments returned by watsonx.ai as a JSON object: "
                        + argumentsNode);
    }

    private synchronized String getBearerToken() {
        if (staticToken != null && !staticToken.isEmpty()) {
            return staticToken;
        }
        final long nowEpochSec = System.currentTimeMillis() / 1000;
        // Refresh 60 seconds before the cached token expires.
        if (cachedIamToken != null && nowEpochSec < iamTokenExpirationEpochSec - 60) {
            return cachedIamToken;
        }

        try {
            final String form =
                    "grant_type=urn%3Aibm%3Aparams%3Aoauth%3Agrant-type%3Aapikey&apikey="
                            + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
            final HttpRequest request =
                    HttpRequest.newBuilder()
                            .uri(URI.create(iamUrl + "/identity/token"))
                            .timeout(requestTimeout)
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .header("Accept", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(form))
                            .build();
            final HttpResponse<String> response = sendWithRetry(request);
            if (response.statusCode() / 100 != 2) {
                throw new RuntimeException(
                        String.format(
                                "IAM token request failed with status %d: %s",
                                response.statusCode(), response.body()));
            }
            final JsonNode tokenResponse = MAPPER.readTree(response.body());
            cachedIamToken = tokenResponse.required("access_token").asText();
            iamTokenExpirationEpochSec =
                    nowEpochSec + tokenResponse.path("expires_in").asLong(3600);
            return cachedIamToken;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while obtaining a watsonx.ai IAM token.", e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private synchronized void invalidateCachedIamToken(String rejectedToken) {
        if (rejectedToken.equals(cachedIamToken)) {
            cachedIamToken = null;
            iamTokenExpirationEpochSec = 0;
        }
    }
}
