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

import com.openai.client.OpenAIClient;
import com.openai.core.ObjectMappers;
import com.openai.models.ChatModel;
import com.openai.models.Reasoning;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseInputItem;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.utils.StringValidationUtils;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAIResponsesSetupConfiguration.MAX_OUTPUT_TOKENS;

/**
 * A <b>dedicated</b> OpenAI chat model integration using the Responses API.
 *
 * <p>Unlike {@link OpenAICompletionsConnection} which uses the Chat Completions API and works with
 * any OpenAI-compatible provider (DeepSeek, DashScope, etc.), this implementation uses OpenAI's
 * Responses API which is specific to OpenAI.
 *
 * <p>For OpenAI-compatible providers that only support the Chat Completions API, use {@link
 * OpenAICompletionsConnection} instead.
 *
 * <p>Supported connection parameters:
 *
 * <ul>
 *   <li><b>api_key</b> (required): OpenAI API key
 *   <li><b>api_base_url</b> (optional): Base URL for OpenAI API (useful for proxies)
 *   <li><b>timeout</b> (optional): API request timeout (default: 60 seconds); zero disables
 *       timeouts. See {@link ResourceDescriptor#getDurationArgument(String, Duration)} for inputs.
 *   <li><b>max_retries</b> (optional): Maximum number of retry attempts; must be non-negative
 *       (default: 3)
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
 *   public static ResourceDesc openAIResponses() {
 *     return ResourceDescriptor.Builder.newBuilder(OpenAIResponsesModelConnection.class.getName())
 *             .addInitialArgument("api_key", System.getenv("OPENAI_API_KEY"))
 *             .addInitialArgument("timeout", Duration.ofSeconds(120))
 *             .addInitialArgument("max_retries", 3)
 *             .build();
 *   }
 * }
 * }</pre>
 */
public class OpenAIResponsesModelConnection extends BaseChatModelConnection {

    private final OpenAIClient client;
    private final Duration timeout;
    private final int maxRetries;

    public OpenAIResponsesModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                new OpenAIResponsesConnectionConfiguration(descriptor.getInitialArguments()));
    }

    OpenAIResponsesModelConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            OpenAIConnectionConfiguration configuration) {
        super(descriptor, resourceContext);
        this.timeout = configuration.timeout();
        this.maxRetries = configuration.get(OpenAIResponsesConnectionConfiguration.MAX_RETRIES);
        this.client = configuration.createClient();
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<org.apache.flink.agenticstreams.api.tools.Tool> tools,
            Map<String, Object> modelParams) {
        Map<String, Object> requestParams =
                modelParams == null ? new HashMap<>() : new HashMap<>(modelParams);
        String modelName =
                StringValidationUtils.requireNonBlank(requestParams.remove("model"), "model");
        ResponseCreateParams params = buildRequest(messages, tools, requestParams, modelName);
        Response response =
                client.responses()
                        .create(params, OpenAIChatCompletionsUtils.requestOptions(modelParams));
        ChatMessage result = OpenAIResponsesUtils.convertResponse(response);

        return new ChatResult(
                result,
                modelName,
                response.idOrThrow(),
                response.usage()
                        .map(
                                usage ->
                                        new TokenUsage(
                                                usage.inputTokensOrThrow(),
                                                usage.outputTokensOrThrow()))
                        .orElse(null),
                response.incompleteDetails()
                        .flatMap(details -> details.reason())
                        .map(
                                reason ->
                                        "max_output_tokens".equals(reason.asString())
                                                ? "length"
                                                : reason.asString())
                        .orElse(null),
                null);
    }

    private ResponseCreateParams buildRequest(
            List<ChatMessage> messages,
            List<org.apache.flink.agenticstreams.api.tools.Tool> tools,
            Map<String, Object> modelParams,
            String modelName) {
        boolean strictMode = Boolean.TRUE.equals(modelParams.remove("strict"));
        modelParams.remove("input");

        List<ResponseInputItem> inputItems = OpenAIResponsesUtils.convertInputItems(messages);

        ResponseCreateParams.Builder builder =
                ResponseCreateParams.builder()
                        .model(ChatModel.of(modelName))
                        .inputOfResponse(inputItems);
        OpenAIChatCompletionsUtils.applyHttpParameters(
                modelParams, builder::putAdditionalHeader, builder::putAdditionalQueryParam);

        if (tools != null && !tools.isEmpty()) {
            modelParams.remove("tools");
            builder.tools(OpenAIResponsesUtils.convertTools(tools, strictMode));
            if (modelParams.containsKey("parallel_tool_calls")) {
                builder.parallelToolCalls((Boolean) modelParams.remove("parallel_tool_calls"));
            }
        } else {
            modelParams.remove("parallel_tool_calls");
        }

        if (modelParams.containsKey("temperature")) {
            Number temperature = (Number) modelParams.remove("temperature");
            builder.temperature(temperature == null ? null : temperature.doubleValue());
        }

        if (modelParams.containsKey("top_p")) {
            Number topP = (Number) modelParams.remove("top_p");
            builder.topP(topP == null ? null : topP.doubleValue());
        }

        String limitKey = MAX_OUTPUT_TOKENS.getKey();
        if (modelParams.containsKey(limitKey)) {
            Integer limit =
                    ResourceConfiguration.parse(MAX_OUTPUT_TOKENS, modelParams.remove(limitKey));
            builder.maxOutputTokens(limit == null ? null : limit.longValue());
        }

        if (modelParams.containsKey("reasoning")) {
            builder.reasoning(
                    ObjectMappers.jsonMapper()
                            .convertValue(modelParams.remove("reasoning"), Reasoning.class));
        }

        if (modelParams.containsKey("store")) {
            builder.store((Boolean) modelParams.remove("store"));
        }

        if (modelParams.containsKey("instructions")) {
            builder.instructions((String) modelParams.remove("instructions"));
        }

        modelParams.forEach(
                (key, value) ->
                        builder.putAdditionalBodyProperty(
                                key, OpenAIResponsesUtils.toJsonValue(value)));

        return builder.build();
    }

    Duration getTimeout() {
        return timeout;
    }

    int getMaxRetries() {
        return maxRetries;
    }

    @Override
    public void close() throws Exception {
        this.client.close();
    }
}
