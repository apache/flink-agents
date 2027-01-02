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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonField;
import com.openai.core.JsonValue;
import com.openai.models.ChatModel;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.ReasoningEffort;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionTool;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.utils.StringValidationUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAICompletionsSetupConfiguration.MAX_COMPLETION_TOKENS;

/**
 * A chat model integration for the OpenAI Chat Completions service using the official Java SDK.
 *
 * <p>Supported connection parameters:
 *
 * <ul>
 *   <li><b>api_key</b> (required): OpenAI API key
 *   <li><b>api_base_url</b> (optional): Base URL for OpenAI API (defaults to
 *       https://api.openai.com/v1)
 *   <li><b>timeout</b> (optional): API request timeout (default: 60 seconds); zero disables
 *       timeouts. See {@link ResourceDescriptor#getDurationArgument(String, Duration)} for inputs.
 *   <li><b>max_retries</b> (optional): Maximum number of retry attempts (default: 3)
 *   <li><b>default_query</b> (optional): URL query parameters for every request. {@code
 *       extra_query} overrides matching keys.
 *   <li><b>default_headers</b> (optional): Map of default headers to include in all requests
 * </ul>
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * public class MyAgent extends Agent {
 *   @ChatModelConnection
 *   public static ResourceDesc openAI() {
 *     return ResourceDescriptor.Builder.newBuilder(OpenAICompletionsConnection.class.getName())
 *             .addInitialArgument("api_key", System.getenv("OPENAI_API_KEY"))
 *             .addInitialArgument("api_base_url", "https://api.openai.com/v1")
 *             .addInitialArgument("timeout", Duration.ofSeconds(120))
 *             .addInitialArgument("max_retries", 3)
 *             .addInitialArgument("default_headers", Map.of("X-Custom-Header", "value"))
 *             .build();
 *   }
 * }
 * }</pre>
 */
public class OpenAICompletionsConnection extends BaseChatModelConnection {

    private static final ObjectMapper mapper = new ObjectMapper();
    private final OpenAIClient client;
    private final Duration timeout;
    private final int maxRetries;

    public OpenAICompletionsConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                new OpenAICompletionsConnectionConfiguration(descriptor.getInitialArguments()));
    }

    OpenAICompletionsConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            OpenAICompatibleConnectionConfiguration configuration) {
        super(descriptor, resourceContext);
        this.timeout = configuration.timeout();
        this.maxRetries = configuration.get(OpenAICompatibleConnectionConfiguration.MAX_RETRIES);
        this.client = configuration.createClient();
    }

    // visible for testing
    Duration getTimeout() {
        return timeout;
    }

    // visible for testing
    int getMaxRetries() {
        return maxRetries;
    }

    // Models for which OpenAI documents json_schema strict Structured Outputs support.
    // Source of truth: https://platform.openai.com/docs/guides/structured-outputs
    //
    // A name carrying a non-text modality marker is rejected before anything else. Audio, realtime,
    // speech and transcription variants expose no json_schema response format even though they
    // share the name prefix of a capable text family, so the marker check has to win over a prefix
    // match rather than merely coexist with it.
    //
    // A text family whose entire lifetime post-dates the Structured Outputs cutoff is matched by
    // name prefix, so its dated snapshots and size variants resolve without enumerating each one.
    //
    // Two cases cannot use a prefix and are matched exactly instead. The gpt-4o family straddles
    // the cutoff — gpt-4o-2024-05-13 predates it and is not capable — so the boundary there is
    // temporal rather than nominal. The o1 family is not uniform: o1 is capable while o1-mini is
    // not, so an "o1" prefix would admit an incapable sibling.
    //
    // A name outside every listed family reports not-capable, which the structured-output query
    // reports as FEASIBLE rather than NATIVE_RECOMMENDED. Within a listed family the prefix assumes
    // capability, so a family variant that ships without json_schema support has to be excluded
    // explicitly, either by a marker that appears in no capable name or by replacing the family
    // prefix with exact names.
    private static final Set<String> NON_TEXT_MODALITY_MARKERS =
            Set.of("-audio", "-realtime", "-tts", "-transcribe");
    private static final Set<String> NATIVE_STRUCTURED_OUTPUT_FAMILY_PREFIXES =
            Set.of(
                    "gpt-4o-mini",
                    "gpt-4o-search-preview",
                    "gpt-4.1",
                    "gpt-5",
                    "gpt-6",
                    "o3",
                    "o4-mini");
    private static final Set<String> NATIVE_STRUCTURED_OUTPUT_MODELS =
            Set.of("gpt-4o", "gpt-4o-2024-08-06", "gpt-4o-2024-11-20", "o1", "o1-2024-12-17");

    @Override
    protected NativeStructuredOutputSupport supportsNativeStructuredOutput(
            Object outputSchema, List<Tool> tools, Map<String, Object> modelParams) {
        if (!canApplyNativeStructuredOutput(outputSchema, tools, modelParams)) {
            return NativeStructuredOutputSupport.INFEASIBLE;
        }
        return modelSupportsNativeStructuredOutput(effectiveModelFor(modelParams))
                ? NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                : NativeStructuredOutputSupport.FEASIBLE;
    }

    /**
     * Whether {@code effectiveModel} is documented to honor a {@code json_schema} response format.
     * Protected so that a subclass serving models outside this allowlist can replace it alone. The
     * answer shapes only the structured-output query; the request carries a schema it is handed
     * whatever this reports.
     *
     * @param effectiveModel the model the request would reach, may be null
     * @return true if the model is known to honor a native schema
     */
    protected boolean modelSupportsNativeStructuredOutput(String effectiveModel) {
        if (effectiveModel == null) {
            return false;
        }
        if (NON_TEXT_MODALITY_MARKERS.stream().anyMatch(effectiveModel::contains)) {
            return false;
        }
        return NATIVE_STRUCTURED_OUTPUT_FAMILY_PREFIXES.stream()
                        .anyMatch(effectiveModel::startsWith)
                || NATIVE_STRUCTURED_OUTPUT_MODELS.contains(effectiveModel);
    }

    /** The request model, or null when the capability query does not name a valid model. */
    private String effectiveModelFor(Map<String, Object> modelParams) {
        Object model = modelParams == null ? null : modelParams.get("model");
        return model instanceof String && !((String) model).isBlank() ? (String) model : null;
    }

    /**
     * Whether a request built from these inputs would carry a native {@code response_format}, the
     * effective model's capability aside.
     *
     * <p>Only a POJO {@link Class} has a native translation here; a {@code RowTypeInfo} wrapped in
     * {@code OutputSchema}, or any other form, has none and keeps the prompt-engineering fallback.
     * Nor does a class whose schema reaches a {@code Map} or a {@code JsonNode}: strict mode closes
     * every object, so the model could return only {@code {}} for one, and the class keeps the
     * fallback too. Nothing else about the request constrains the native branch, so neither the
     * tools nor the parameters are read: this connection sends a native schema alongside bound
     * tools, and the one parameter that would matter is the model, which is the capability question
     * this excludes.
     *
     * @param outputSchema the schema the request would carry, or null for an unconstrained request
     * @param tools not read; bound tools do not stop this connection sending a native schema
     * @param modelParams not read
     * @return true if {@code outputSchema} is a POJO {@link Class} that reaches no {@code Map} or
     *     {@code JsonNode}
     */
    private boolean canApplyNativeStructuredOutput(
            Object outputSchema, List<Tool> tools, Map<String, Object> modelParams) {
        return outputSchema instanceof Class
                && OpenAIChatCompletionsUtils.canDescribeNatively((Class<?>) outputSchema);
    }

    /**
     * Returns the model response. When the provider reports a finish reason it is carried verbatim
     * in {@link ChatResult#getFinishReason()}, including values outside the documented set, and the
     * entry is absent when the provider reports none.
     */
    @Override
    public ChatResult chat(
            List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
        return doChat(messages, tools, modelParams, null);
    }

    /**
     * Returns the model response. When the provider reports a finish reason it is carried verbatim
     * in {@link ChatResult#getFinishReason()}, including values outside the documented set, and the
     * entry is absent when the provider reports none.
     */
    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        return doChat(messages, tools, modelParams, outputSchema);
    }

    private ChatResult doChat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        ChatCompletionCreateParams params =
                buildRequest(messages, tools, modelParams, outputSchema);
        ChatCompletion completion =
                client.chat()
                        .completions()
                        .create(params, OpenAIChatCompletionsUtils.requestOptions(modelParams));
        ChatCompletion.Choice choice = completion.choicesOrThrow().get(0);
        ChatMessage response =
                OpenAIChatCompletionsUtils.convertFromOpenAIMessage(
                        choice.messageOrThrow(),
                        OpenAIChatCompletionsUtils.requestedAudioFormat(modelParams));

        return new ChatResult(
                response,
                effectiveModelFor(modelParams),
                completion.idOrThrow(),
                completion
                        .usage()
                        .map(
                                usage ->
                                        new TokenUsage(
                                                usage.promptTokensOrThrow(),
                                                usage.completionTokensOrThrow()))
                        .orElse(null),
                choice._finishReason().asKnown().map(reason -> reason.asString()).orElse(null),
                null);
    }

    // Package-private so the request body (including the native response_format) can be asserted
    // without issuing a live API call through the final OpenAI client.
    ChatCompletionCreateParams buildRequest(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> rawModelParams,
            Object outputSchema) {
        Map<String, Object> modelParams =
                rawModelParams == null ? new HashMap<>() : new HashMap<>(rawModelParams);

        boolean strictMode = Boolean.TRUE.equals(modelParams.remove("strict"));
        String modelName =
                StringValidationUtils.requireNonBlank(modelParams.remove("model"), "model");
        modelParams.remove("messages");

        ChatCompletionCreateParams.Builder builder =
                ChatCompletionCreateParams.builder()
                        .model(ChatModel.of(modelName))
                        .messages(OpenAIChatCompletionsUtils.convertToOpenAIMessages(messages));
        OpenAIChatCompletionsUtils.applyHttpParameters(
                modelParams, builder::putAdditionalHeader, builder::putAdditionalQueryParam);

        if (tools != null && !tools.isEmpty()) {
            modelParams.remove("tools");
            builder.tools(convertTools(tools, strictMode));
            if (modelParams.containsKey("parallel_tool_calls")) {
                builder.parallelToolCalls(
                        JsonField.ofNullable((Boolean) modelParams.remove("parallel_tool_calls")));
            }
        } else {
            modelParams.remove("parallel_tool_calls");
        }

        // Native structured output applies only for a POJO Class schema; a RowTypeInfo (wrapped in
        // OutputSchema) carries no response_format.
        //
        // The feasibility check is shared with the structured-output query rather than restated, so
        // the branch applies whenever the query answers other than INFEASIBLE. Model capability is
        // not asked: a caller that hands this connection a schema has already chosen to send it.
        if (canApplyNativeStructuredOutput(outputSchema, tools, rawModelParams)) {
            modelParams.remove("response_format");
            builder.responseFormat(
                    OpenAIChatCompletionsUtils.toNativeResponseFormat((Class<?>) outputSchema));
        }

        if (modelParams.containsKey("temperature")) {
            Number temperature = (Number) modelParams.remove("temperature");
            builder.temperature(temperature == null ? null : temperature.doubleValue());
        }

        String limitKey = MAX_COMPLETION_TOKENS.getKey();
        if (modelParams.containsKey(limitKey)) {
            Integer limit =
                    ResourceConfiguration.parse(
                            MAX_COMPLETION_TOKENS, modelParams.remove(limitKey));
            builder.maxCompletionTokens(limit == null ? null : limit.longValue());
        }

        if (modelParams.containsKey("top_p")) {
            Number topP = (Number) modelParams.remove("top_p");
            builder.topP(topP == null ? null : topP.doubleValue());
        }

        if (modelParams.containsKey("store")) {
            builder.store((Boolean) modelParams.remove("store"));
        }

        if (modelParams.containsKey("reasoning_effort")) {
            String effort = (String) modelParams.remove("reasoning_effort");
            builder.reasoningEffort(effort == null ? null : ReasoningEffort.of(effort));
        }

        modelParams.forEach(
                (key, value) -> builder.putAdditionalBodyProperty(key, toJsonValue(value)));

        return builder.build();
    }

    private List<ChatCompletionTool> convertTools(List<Tool> tools, boolean strictMode) {
        List<ChatCompletionTool> openaiTools = new ArrayList<>(tools.size());
        for (Tool tool : tools) {
            ToolMetadata metadata = tool.getMetadata();
            FunctionDefinition.Builder functionBuilder =
                    FunctionDefinition.builder()
                            .name(metadata.getName())
                            .description(metadata.getDescription());

            String schema = metadata.getInputSchema();
            if (schema != null && !schema.isBlank()) {
                functionBuilder.parameters(parseFunctionParameters(schema));
            }

            if (strictMode) {
                functionBuilder.strict(true);
            }

            ChatCompletionFunctionTool functionTool =
                    ChatCompletionFunctionTool.builder()
                            .function(functionBuilder.build())
                            .type(JsonValue.from("function"))
                            .build();

            openaiTools.add(ChatCompletionTool.ofFunction(functionTool));
        }
        return openaiTools;
    }

    private FunctionParameters parseFunctionParameters(String schemaJson) {
        try {
            JsonNode root = mapper.readTree(schemaJson);
            if (root == null || !root.isObject()) {
                return FunctionParameters.builder().build();
            }

            FunctionParameters.Builder builder = FunctionParameters.builder();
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

    private JsonValue toJsonValue(Object value) {
        if (value instanceof JsonValue) {
            return (JsonValue) value;
        }
        if (value instanceof String
                || value instanceof Number
                || value instanceof Boolean
                || value == null) {
            return JsonValue.from(value);
        }
        return JsonValue.fromJsonNode(mapper.valueToTree(value));
    }

    @Override
    public void close() throws Exception {
        this.client.close();
    }
}
