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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.azure.AzureOpenAIServiceVersion;
import com.openai.azure.AzureUrlPathMode;
import com.openai.azure.credential.AzureApiKeyCredential;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.core.RequestOptions;
import com.openai.models.ChatModel;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionTool;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.TokenUsage;
import org.apache.flink.agents.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agents.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.utils.StringValidationUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIConnectionConfiguration.API_KEY;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIConnectionConfiguration.API_VERSION;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIConnectionConfiguration.AZURE_ENDPOINT;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIConnectionConfiguration.AZURE_URL_PATH_MODE;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIConnectionConfiguration.DEFAULT_HEADERS;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIConnectionConfiguration.DEFAULT_QUERY;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIConnectionConfiguration.MAX_RETRIES;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAISetupConfiguration.EXTRA_HEADERS;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAISetupConfiguration.EXTRA_QUERY;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAISetupConfiguration.MAX_COMPLETION_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAISetupConfiguration.TIMEOUT;

/**
 * Chat model integration for Azure OpenAI Service. Built on the openai-java SDK using its built-in
 * Azure support ({@link AzureOpenAIServiceVersion}, {@link AzureApiKeyCredential}).
 *
 * <p>Direct callers of {@code chat} supply a flat map of provider parameters. Use {@link
 * AzureOpenAIChatModelSetup} for setup defaults and per-call overrides.
 *
 * <p>Required connection arguments:
 *
 * <ul>
 *   <li><b>api_key</b>: Azure OpenAI API key
 *   <li><b>api_version</b>: Azure OpenAI REST API version (e.g., {@code "2024-02-01"})
 *   <li><b>azure_endpoint</b>: base URL for the Azure OpenAI deployment — either a direct Azure
 *       resource (e.g., {@code "https://your-resource.openai.azure.com"}) or a proxy/gateway URL
 *       that fronts an Azure OpenAI service. Custom gateway hostnames also require setting {@code
 *       azure_url_path_mode} below.
 * </ul>
 *
 * <p>Optional connection arguments:
 *
 * <ul>
 *   <li><b>default_headers</b>: HTTP headers for every request. The SDK sets {@code api-key}.
 *   <li><b>default_query</b>: query parameters for every request. Use {@code api_version} for the
 *       Azure API version.
 *   <li><b>timeout</b>: request timeout up to 2147483647 ms (default 60 seconds). Unitless integers
 *       are milliseconds. Zero disables timeouts.
 *   <li><b>max_retries</b>: number of retries after the first attempt (default 3). Zero disables
 *       retries.
 *   <li><b>azure_url_path_mode</b> (String): one of {@code "AUTO"}, {@code "LEGACY"}, or {@code
 *       "UNIFIED"} (default {@code "AUTO"}). Controls how the SDK constructs Azure OpenAI request
 *       URLs. In {@code AUTO} mode the SDK only treats the endpoint as Azure when its hostname
 *       matches a known suffix (e.g. {@code .openai.azure.com}); custom gateways that proxy Azure
 *       OpenAI need {@code LEGACY} to force the {@code /openai/deployments/{model}} path.
 * </ul>
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @ChatModelConnection
 * public static ResourceDescriptor azureOpenAIConnection() {
 *   return ResourceDescriptor.Builder.newBuilder(
 *               AzureOpenAIChatModelConnection.class.getName())
 *           .addInitialArgument("api_key", System.getenv("AZURE_OPENAI_API_KEY"))
 *           .addInitialArgument("api_version", "2024-02-01")
 *           .addInitialArgument("azure_endpoint", "https://my-resource.openai.azure.com")
 *           .build();
 * }
 * }</pre>
 */
public class AzureOpenAIChatModelConnection extends BaseChatModelConnection {

    private static final ObjectMapper mapper = new ObjectMapper();

    private static final Set<String> REQUEST_OWNED_PARAMS =
            Set.of("messages", "tools", "output_schema", "additional_kwargs");

    // Models that both have documented json_schema strict Structured Outputs support and are served
    // on the Chat Completions API, which is the API this connection calls. The set is that
    // intersection, taken from two sources:
    // https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/structured-outputs lists the
    // models supporting Structured Outputs on any API, and
    // https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/reasoning carries the
    // per-model feature table whose "Chat Completions API" row excludes the models Azure serves
    // only on the Responses API.
    //
    // Matching is exact, never by prefix: Azure exposes a deployment's model name and model version
    // as separate properties, so a name carries no version to discriminate on. The documented list
    // includes gpt-4o only at versions 2024-08-06 and 2024-11-20 while version 2024-05-13 is
    // unsupported, so a bare "gpt-4o" is ambiguous and is deliberately absent from the set below.
    // An unrecognized name reports not-capable, which the structured-output query reports as
    // FEASIBLE rather than NATIVE_RECOMMENDED.
    private static final Set<String> NATIVE_STRUCTURED_OUTPUT_MODELS =
            Set.of(
                    "gpt-5.1",
                    "gpt-5.1-chat",
                    "gpt-5",
                    "gpt-5-mini",
                    "gpt-5-nano",
                    "o3-mini",
                    "o1",
                    "gpt-4o-mini",
                    "gpt-4.1",
                    "gpt-4.1-nano",
                    "gpt-4.1-mini",
                    "o4-mini",
                    "o3");

    // Date prefix of 2024-08-01-preview, the earliest api-version Azure documents as supporting
    // structured outputs.
    private static final String MIN_STRUCTURED_OUTPUT_API_VERSION = "2024-08-01";

    // Leading zero-padded YYYY-MM-DD date of the api-version form Azure documents, which is a date
    // optionally carrying a suffix such as -preview.
    private static final Pattern API_VERSION_DATE_PREFIX = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}");

    private final OpenAIClient client;
    private final Duration timeout;
    private final int maxRetries;

    private final String apiVersion;

    public AzureOpenAIChatModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);

        AzureOpenAIConnectionConfiguration configuration =
                new AzureOpenAIConnectionConfiguration(descriptor.getInitialArguments());
        this.apiVersion = configuration.get(API_VERSION);
        this.timeout = configuration.timeout();
        this.maxRetries = configuration.get(MAX_RETRIES);
        OpenAIOkHttpClient.Builder builder =
                OpenAIOkHttpClient.builder()
                        .baseUrl(configuration.get(AZURE_ENDPOINT))
                        .credential(AzureApiKeyCredential.create(configuration.get(API_KEY)))
                        .azureServiceVersion(AzureOpenAIServiceVersion.fromString(apiVersion))
                        .azureUrlPathMode(
                                AzureUrlPathMode.valueOf(configuration.get(AZURE_URL_PATH_MODE)))
                        .timeout(OpenAIChatCompletionsUtils.toSdkTimeout(timeout))
                        .maxRetries(maxRetries);
        if (configuration.get(DEFAULT_HEADERS) != null) {
            configuration.get(DEFAULT_HEADERS).forEach(builder::putHeader);
        }
        if (configuration.get(DEFAULT_QUERY) != null) {
            configuration.get(DEFAULT_QUERY).forEach(builder::putQueryParam);
        }
        this.client = builder.build();
    }

    // visible for testing
    Duration getTimeout() {
        return timeout;
    }

    // visible for testing
    int getMaxRetries() {
        return maxRetries;
    }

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
     * Whether Azure documents json_schema strict support for {@code effectiveModel}.
     *
     * <p>{@code effectiveModel} is the model backing an Azure deployment, not the deployment name.
     * See the allowlist above for the source of truth and for why the match is exact. An
     * unrecognized model reports {@code false}. The answer shapes only the structured-output query;
     * the request carries a schema it is handed whatever this reports.
     *
     * <p>Reads no instance state, so capability stays answerable independently of how the
     * connection was configured.
     */
    private boolean modelSupportsNativeStructuredOutput(String effectiveModel) {
        if (effectiveModel == null || effectiveModel.isEmpty()) {
            return false;
        }
        return NATIVE_STRUCTURED_OUTPUT_MODELS.contains(effectiveModel);
    }

    /**
     * The model backing the deployment, read from {@code model_of_azure_deployment}.
     *
     * <p>The {@code model} parameter carries the deployment name the request is issued against.
     * That name is chosen by the user, and although it commonly echoes the model behind it, nothing
     * keeps the two in step once the deployment is repointed, so it is never the answer here.
     * Leaving the backing model unset reports even a capable deployment {@code FEASIBLE} rather
     * than classifying a deployment name on its spelling.
     */
    private String effectiveModelFor(Map<String, Object> modelParams) {
        return modelParams == null ? null : (String) modelParams.get("model_of_azure_deployment");
    }

    /**
     * Whether the configured api-version reaches the structured-output floor.
     *
     * <p>Azure documents {@code 2024-08-01-preview} as the first api-version supporting structured
     * outputs, and whether an older version rejects {@code response_format} or silently ignores it
     * is not documented. The request therefore never carries {@code response_format} below the
     * floor, which is safe under either behavior.
     *
     * <p>Only the documented api-version form is classified, a zero-padded {@code YYYY-MM-DD} date
     * optionally suffixed {@code -preview}; over that form comparing the leading date
     * lexicographically is exact. A value of any other shape, including the GA {@code v1} literal,
     * reports {@code false} and keeps the prompt fallback. That is the right answer for {@code v1}
     * under the default {@code AUTO} path mode against a resource endpoint, where the request is
     * built on the deployment-scoped path {@code /openai/deployments/{deployment}/chat/completions}
     * with the api-version carried as a query parameter, so the literal is sent as {@code
     * ?api-version=v1} rather than selecting Azure's {@code /openai/v1} endpoint. Under {@code
     * UNIFIED}, or an endpoint already ending in {@code /openai/v1}, the request does reach the
     * unified endpoint, and reporting not-capable there costs only the prompt fallback. The
     * constructor rejects a null or blank api-version, so no value of that shape reaches here.
     */
    private boolean apiVersionSupportsStructuredOutput() {
        if (!API_VERSION_DATE_PREFIX.matcher(apiVersion).lookingAt()) {
            return false;
        }
        return apiVersion
                        .substring(0, MIN_STRUCTURED_OUTPUT_API_VERSION.length())
                        .compareTo(MIN_STRUCTURED_OUTPUT_API_VERSION)
                >= 0;
    }

    /**
     * Whether {@code outputSchema} is a form this connection could translate into a native {@code
     * response_format}, the effective model's capability aside.
     *
     * <p>Two conditions. Only a POJO {@link Class} has a native translation here, and only one
     * whose schema reaches no {@code Map} or {@code JsonNode}: strict mode closes every object, so
     * the model could return only {@code {}} for one. A {@code RowTypeInfo} wrapped in {@code
     * OutputSchema}, or any other form, has none. And the configured api-version has to reach the
     * structured-output floor, which is a property of this connection rather than of the request.
     *
     * <p>A caller-supplied {@code response_format} does not affect feasibility. The request builder
     * rejects a conflicting format when applying a native schema, so the caller sees the conflict
     * instead of silently losing the schema.
     *
     * <p>Neither the tools nor the parameters are read: this connection sends a native schema
     * alongside bound tools, and the parameter that would matter is the model backing the
     * deployment, which is the capability question this excludes.
     *
     * @param outputSchema the schema the request would carry, or null for an unconstrained request
     * @param tools not read; bound tools do not stop this connection sending a native schema
     * @param modelParams not read
     * @return true if {@code outputSchema} is a POJO {@link Class} that reaches no {@code Map} or
     *     {@code JsonNode} and the configured api-version reaches the structured-output floor; a
     *     caller-supplied {@code response_format} does not make it false, and the request builder
     *     raises on that conflict
     */
    private boolean canApplyNativeStructuredOutput(
            Object outputSchema, List<Tool> tools, Map<String, Object> modelParams) {
        return outputSchema instanceof Class
                && apiVersionSupportsStructuredOutput()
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
     * Translates {@code outputSchema} into Azure's native strict {@code response_format}
     * json_schema when it is a POJO {@link Class} and the configured api-version reaches {@code
     * 2024-08-01-preview}, whatever model backs the deployment. Any other combination leaves the
     * request unconstrained.
     *
     * <p>When the provider reports a finish reason it is carried verbatim in {@link
     * ChatResult#getFinishReason()}, including values outside the documented set, and the entry is
     * absent when the provider reports none.
     *
     * @throws IllegalArgumentException if the schema is applied natively and the caller supplies a
     *     non-null {@code response_format}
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
        return toResponse(
                client.chat().completions().create(params, requestOptions(modelParams)),
                modelParams);
    }

    static RequestOptions requestOptions(Map<String, Object> modelParams) {
        Duration timeout = ResourceConfiguration.parse(TIMEOUT, modelParams.get(TIMEOUT.getKey()));
        if (timeout == null) {
            return RequestOptions.none();
        }
        return RequestOptions.builder()
                .timeout(
                        OpenAIChatCompletionsUtils.toSdkTimeout(
                                OpenAIChatCompletionsUtils.normalizeTimeout(timeout)))
                .build();
    }

    // Package-private so response handling can be asserted against a constructed completion without
    // issuing a live API call through the final OpenAI client.
    ChatResult toResponse(ChatCompletion completion, Map<String, Object> modelParams) {
        // Read from the caller's map rather than the copy buildRequest consumed, and read without
        // consuming: a caller may reuse the same map across calls. The map is assembled fresh for
        // each call and no one retains it, so reading it once the response has arrived yields the
        // same value as reading it before the request was issued. Token metrics report the model
        // backing the deployment.
        String modelOfAzureDeployment =
                modelParams != null ? (String) modelParams.get("model_of_azure_deployment") : null;

        ChatCompletion.Choice choice = completion.choicesOrThrow().get(0);
        ChatMessage response =
                OpenAIChatCompletionsUtils.convertFromOpenAIMessage(choice.messageOrThrow());

        return new ChatResult(
                response,
                modelOfAzureDeployment,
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
        Map<String, Object> mutableArgs =
                rawModelParams != null ? new HashMap<>(rawModelParams) : new HashMap<>();

        for (String key : REQUEST_OWNED_PARAMS) {
            if (mutableArgs.containsKey(key)) {
                throw new IllegalArgumentException("Model parameters must not contain " + key);
            }
        }
        String azureDeployment =
                StringValidationUtils.requireNonBlank(mutableArgs.remove("model"), "model");
        // Read by the structured-output query and the token metrics, never sent to the provider.
        mutableArgs.remove("model_of_azure_deployment");

        ChatCompletionCreateParams.Builder builder =
                ChatCompletionCreateParams.builder()
                        .model(ChatModel.of(azureDeployment))
                        .messages(OpenAIChatCompletionsUtils.convertToOpenAIMessages(messages));

        if (tools != null && !tools.isEmpty()) {
            builder.tools(convertTools(tools));
        }

        // Native structured output applies only for a POJO Class schema on an api-version at or
        // above the floor; a RowTypeInfo (wrapped in OutputSchema) carries no response_format.
        //
        // The feasibility check is shared with the structured-output query rather than restated,
        // so the branch applies whenever the query answers other than INFEASIBLE. Model capability
        // is not asked: a caller that hands this connection a schema has already chosen to send it.
        if (canApplyNativeStructuredOutput(outputSchema, tools, rawModelParams)) {
            Class<?> schemaClass = (Class<?>) outputSchema;
            if (mutableArgs.remove("response_format") != null) {
                throw new IllegalArgumentException(
                        "The "
                                + schemaClass.getSimpleName()
                                + " output schema is sent as response_format. Remove the caller's"
                                + " response_format or omit the output schema.");
            }
            builder.responseFormat(OpenAIChatCompletionsUtils.toNativeResponseFormat(schemaClass));
        }

        if (mutableArgs.containsKey("temperature")) {
            Number temperature = (Number) mutableArgs.remove("temperature");
            builder.temperature(temperature == null ? null : temperature.doubleValue());
        }

        String limitKey = MAX_COMPLETION_TOKENS.getKey();
        if (mutableArgs.containsKey(limitKey)) {
            Integer limit =
                    ResourceConfiguration.parse(
                            MAX_COMPLETION_TOKENS, mutableArgs.remove(limitKey));
            builder.maxCompletionTokens(limit == null ? null : limit.longValue());
        }

        mutableArgs.remove(TIMEOUT.getKey());
        Map<String, String> headers =
                ResourceConfiguration.parse(
                        EXTRA_HEADERS, mutableArgs.remove(EXTRA_HEADERS.getKey()));
        Map<String, String> query =
                ResourceConfiguration.parse(EXTRA_QUERY, mutableArgs.remove(EXTRA_QUERY.getKey()));

        if (headers != null) {
            AzureOpenAIConnectionConfiguration.validateHeaders(EXTRA_HEADERS.getKey(), headers);
            headers.forEach(builder::putAdditionalHeader);
        }
        if (query != null) {
            AzureOpenAIConnectionConfiguration.validateQuery(EXTRA_QUERY.getKey(), query);
            query.forEach(builder::putAdditionalQueryParam);
        }

        mutableArgs.forEach(
                (key, value) -> builder.putAdditionalBodyProperty(key, toJsonValue(value)));
        return builder.build();
    }

    @Override
    public void close() throws Exception {
        this.client.close();
    }

    private List<ChatCompletionTool> convertTools(List<Tool> tools) {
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
}
