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

package org.apache.flink.agenticstreams.integrations.chatmodels.bedrock;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.integrations.chatmodels.common.PojoJsonSchemaGenerator;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.api.RetryStrategy;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClientBuilder;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.InferenceConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.JsonSchemaDefinition;
import software.amazon.awssdk.services.bedrockruntime.model.OutputConfig;
import software.amazon.awssdk.services.bedrockruntime.model.OutputFormat;
import software.amazon.awssdk.services.bedrockruntime.model.OutputFormatStructure;
import software.amazon.awssdk.services.bedrockruntime.model.OutputFormatType;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ToolConfiguration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.apache.flink.agenticstreams.integrations.chatmodels.bedrock.BedrockConnectionConfiguration.MAX_RETRIES;
import static org.apache.flink.agenticstreams.integrations.chatmodels.bedrock.BedrockConnectionConfiguration.REGION;
import static org.apache.flink.agenticstreams.integrations.chatmodels.bedrock.BedrockSetupConfiguration.MAX_TOKENS;
import static org.apache.flink.agenticstreams.integrations.chatmodels.bedrock.BedrockSetupConfiguration.MODEL;
import static org.apache.flink.agenticstreams.integrations.chatmodels.bedrock.BedrockSetupConfiguration.TEMPERATURE;

/**
 * Bedrock Converse API chat model connection for flink-agents.
 *
 * <p>Uses the Converse API which provides a unified interface across all Bedrock models with native
 * tool calling support. Authentication is handled via SigV4 using the default AWS credentials
 * chain.
 *
 * <p>Reasoning content preserves signed text and redacted data for history replay.
 *
 * <p>See {@link BedrockConnectionConfiguration} for the AWS region and retry settings. The AWS SDK
 * resolves omitted settings. Supply the model on {@link BedrockChatModelSetup} or in the parameters
 * of a direct chat call.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @ChatModelConnection
 * public static ResourceDescriptor bedrockConnection() {
 *     return ResourceDescriptor.Builder.newBuilder(BedrockChatModelConnection.class.getName())
 *             .addInitialArgument("region", "us-east-1")
 *             .build();
 * }
 * }</pre>
 */
public class BedrockChatModelConnection extends BaseChatModelConnection {

    // Models AWS documents structured-output support for on the bedrock-runtime endpoint. There is
    // no single list page: the feature page delegates the per-model answer to the individual model
    // cards, where each card carries it as a "Structured outputs" bullet in the Supported or Not
    // Supported column of its "Features supported using bedrock-runtime endpoint" table.
    //
    // The ids are the Model ID column of each card's Programmatic Access table, read from the
    // bedrock-runtime row. A card commonly prints a different id for bedrock-mantle and can carry
    // opposite verdicts for the two, so the endpoint an id was read from is part of what makes the
    // entry correct. This connection calls Converse on bedrock-runtime.
    //
    // Matching is exact, never by prefix. A Bedrock id already pins the vendor, the snapshot date
    // and the version in one string, so there is no alias for a prefix to cover, and a prefix would
    // over-capture: "qwen.qwen3" admits qwen.qwen3-vl-235b-a22b, which AWS documents as not
    // supported, and "anthropic.claude-sonnet-4" admits anthropic.claude-sonnet-4-20250514-v1:0,
    // whose card carries no answer at all. Exact matching also keeps irregular id shapes correct
    // with no normalisation rule: mistral.mistral-large-3-675b-instruct carries no version suffix,
    // openai.gpt-oss-120b-1:0 carries "-1:0" rather than "-v1:0".
    //
    // A card whose capability table carries the bullet in neither column is undocumented rather
    // than negative, and is absent from this set for that reason.
    private static final Set<String> NATIVE_STRUCTURED_OUTPUT_MODELS =
            Set.of(
                    "anthropic.claude-sonnet-4-5-20250929-v1:0",
                    "anthropic.claude-opus-4-5-20251101-v1:0",
                    "anthropic.claude-haiku-4-5-20251001-v1:0",
                    "anthropic.claude-opus-4-6-v1",
                    "anthropic.claude-sonnet-4-6",
                    "deepseek.v3-v1:0",
                    "deepseek.v3.2",
                    "google.gemma-3-12b-it",
                    "google.gemma-3-27b-it",
                    "minimax.minimax-m2",
                    "minimax.minimax-m2.1",
                    "minimax.minimax-m2.5",
                    "mistral.mistral-large-3-675b-instruct",
                    "mistral.devstral-2-123b",
                    "mistral.magistral-small-2509",
                    "mistral.ministral-3-14b-instruct",
                    "mistral.ministral-3-3b-instruct",
                    "mistral.ministral-3-8b-instruct",
                    "mistral.voxtral-mini-3b-2507",
                    "mistral.voxtral-small-24b-2507",
                    "moonshot.kimi-k2-thinking",
                    "moonshotai.kimi-k2.5",
                    "nvidia.nemotron-nano-12b-v2",
                    "nvidia.nemotron-nano-3-30b",
                    "nvidia.nemotron-nano-9b-v2",
                    "nvidia.nemotron-super-3-120b",
                    "openai.gpt-oss-120b-1:0",
                    "openai.gpt-oss-20b-1:0",
                    "openai.gpt-5.6-luna",
                    "openai.gpt-oss-safeguard-120b",
                    "openai.gpt-oss-safeguard-20b",
                    "qwen.qwen3-235b-a22b-2507-v1:0",
                    "qwen.qwen3-32b-v1:0",
                    "qwen.qwen3-coder-30b-a3b-v1:0",
                    "qwen.qwen3-coder-480b-a35b-v1:0",
                    "qwen.qwen3-coder-next",
                    "qwen.qwen3-next-80b-a3b",
                    "writer.palmyra-vision-7b",
                    "zai.glm-4.7",
                    "zai.glm-4.7-flash",
                    "zai.glm-5");

    // A cross-Region inference profile id is a model id behind a geographic or global prefix, and
    // AWS documents structured output as working through cross-Region inference. The prefix set is
    // open-ended — the documentation names members by example and states that new profiles may
    // be created — so a leading segment is matched by shape rather than against a fixed list,
    // which would already have missed the documented us-gov. profiles. The charset excludes ":"
    // and "/", so no ARN can be shortened this way. The strip is attempted only after the id itself
    // fails to match, so a listed model id always matches as itself.
    private static final Pattern INFERENCE_PROFILE_PREFIX = Pattern.compile("^[a-z0-9-]+\\.(.+)$");

    private final BedrockRuntimeClient client;

    public BedrockChatModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(descriptor, resourceContext, createClient(descriptor));
    }

    BedrockChatModelConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            BedrockRuntimeClient client) {
        super(descriptor, resourceContext);
        this.client = client;
    }

    static BedrockRuntimeClient createClient(ResourceDescriptor descriptor) {
        BedrockConnectionConfiguration config =
                BedrockConnectionConfiguration.fromArguments(descriptor.getInitialArguments());
        BedrockRuntimeClientBuilder builder = BedrockRuntimeClient.builder();
        String region = config.get(REGION);
        if (region != null) {
            builder.region(Region.of(region));
        }
        RetryMode mode = config.retryMode();
        if (mode != null) {
            builder.overrideConfiguration(override -> override.retryStrategy(mode));
        }
        Integer retries = config.get(MAX_RETRIES);
        if (retries != null) {
            int attempts = (int) Math.min((long) retries + 1, Integer.MAX_VALUE);
            // A builder-level retry override can reset the mode selected by AWS_DEFAULTS_MODE.
            // A plugin sees the resolved strategy and changes only its attempt limit.
            builder.addPlugin(
                    clientConfig -> {
                        ClientOverrideConfiguration override = clientConfig.overrideConfiguration();
                        RetryStrategy strategy = override.retryStrategy().orElseThrow();
                        clientConfig.overrideConfiguration(
                                override.toBuilder()
                                        .retryStrategy(
                                                strategy.toBuilder().maxAttempts(attempts).build())
                                        .build());
                    });
        }
        return builder.build();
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
     * Whether AWS documents structured-output support for {@code effectiveModel}.
     *
     * <p>See the allowlist above for the source of truth, for why the match is exact, and for why a
     * geographic or global inference-profile prefix is stripped before it.
     *
     * <p>Every ARN reports {@code false}. A provisioned-throughput, imported-model,
     * custom-model-deployment, application-inference-profile or marketplace-endpoint ARN identifies
     * a resource without naming the model behind it, and a prompt-router ARN names a set whose
     * member is chosen per request, so for none of them is an answer derivable from the identifier
     * the request carries. An unrecognized identifier reports {@code false}. The answer shapes only
     * the structured-output query; the request carries a schema it is handed whatever this reports.
     *
     * <p>Reads no instance state, so capability stays answerable independently of how the
     * connection was configured.
     */
    private boolean modelSupportsNativeStructuredOutput(String effectiveModel) {
        // Load-bearing: the allowlist is an immutable Set, whose contains(null) throws rather than
        // reporting absence.
        if (effectiveModel == null || effectiveModel.isBlank()) {
            return false;
        }
        if (NATIVE_STRUCTURED_OUTPUT_MODELS.contains(effectiveModel)) {
            return true;
        }
        Matcher profile = INFERENCE_PROFILE_PREFIX.matcher(effectiveModel);
        return profile.matches() && NATIVE_STRUCTURED_OUTPUT_MODELS.contains(profile.group(1));
    }

    /** The request model, or null when the capability query does not name a valid model. */
    private String effectiveModelFor(Map<String, Object> modelParams) {
        Object model = modelParams != null ? modelParams.get(MODEL.getKey()) : null;
        return model instanceof String && !((String) model).isBlank() ? (String) model : null;
    }

    /**
     * Whether a request built from these inputs would carry a native {@code outputConfig}, the
     * effective model's capability aside.
     *
     * <p>Only a POJO {@link Class} has a native translation here; a {@code RowTypeInfo} wrapped in
     * {@code OutputSchema}, or any other form, has none and keeps the prompt-engineering fallback.
     * Nothing else about the request constrains the native branch, so neither the tools nor the
     * parameters are read: this connection sends a native schema alongside bound tools, and the one
     * parameter that would matter is the model, which is the capability question this excludes.
     *
     * @param outputSchema the schema the request would carry, or null for an unconstrained request
     * @param tools not read; bound tools do not stop this connection sending a native schema
     * @param modelParams not read
     * @return true if {@code outputSchema} is a POJO {@link Class}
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
     * Translates {@code outputSchema} into Converse's native {@code outputConfig} when it is a POJO
     * {@link Class}, whatever the effective model. Any other schema form, notably a {@code
     * RowTypeInfo} wrapped in {@code OutputSchema}, leaves the request unconstrained.
     */
    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        ConverseRequest request = buildRequest(messages, tools, modelParams, outputSchema);
        String modelId = request.modelId();

        ConverseResponse response = client.converse(request);

        return new ChatResult(
                BedrockChatUtils.convertResponse(response),
                modelId,
                null,
                response.usage() == null
                        ? null
                        : new TokenUsage(
                                response.usage().inputTokens().longValue(),
                                response.usage().outputTokens().longValue()),
                "max_tokens".equals(response.stopReasonAsString())
                        ? "length"
                        : ("guardrail_intervened".equals(response.stopReasonAsString())
                                ? "content_filter"
                                : response.stopReasonAsString()),
                null);
    }

    /**
     * Translate the flink-agents call arguments into a Converse request: the effective model id,
     * the SYSTEM/conversation message split, the tool configuration, the inference configuration,
     * and the native output configuration when the schema admits one.
     *
     * <p>Package-private so a test can assert the request body without issuing a live call through
     * the Bedrock runtime client.
     *
     * @param messages the conversation, SYSTEM messages included; must not be null
     * @param tools the tools to advertise, or {@code null} / empty for none
     * @param modelParams flat request parameters, including the required model ID. Model-specific
     *     fields are sent through Converse's additionalModelRequestFields.
     * @param outputSchema the schema the response should conform to, or {@code null} for an
     *     unconstrained response; applied natively for a POJO {@link Class} on any model, and
     *     otherwise left off the request
     * @return the request to send to Converse
     */
    ConverseRequest buildRequest(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        String modelId = modelParams == null ? null : (String) modelParams.get(MODEL.getKey());
        if (modelId == null) {
            throw new IllegalArgumentException("model is required for Bedrock Converse");
        }

        List<ChatMessage> systemMsgs =
                messages.stream()
                        .filter(m -> m.getRole() == MessageRole.SYSTEM)
                        .collect(Collectors.toList());
        List<ChatMessage> conversationMsgs =
                messages.stream()
                        .filter(m -> m.getRole() != MessageRole.SYSTEM)
                        .collect(Collectors.toList());

        ConverseRequest.Builder requestBuilder =
                ConverseRequest.builder()
                        .modelId(modelId)
                        .messages(BedrockChatUtils.mergeMessages(conversationMsgs));

        if (!systemMsgs.isEmpty()) {
            requestBuilder.system(
                    systemMsgs.stream()
                            .map(m -> SystemContentBlock.builder().text(m.getText()).build())
                            .collect(Collectors.toList()));
        }

        if (tools != null && !tools.isEmpty()) {
            requestBuilder.toolConfig(
                    ToolConfiguration.builder()
                            .tools(
                                    tools.stream()
                                            .map(BedrockChatUtils::toBedrockTool)
                                            .collect(Collectors.toList()))
                            .build());
        }

        Map<String, Object> extras = new HashMap<>(modelParams);
        extras.remove(MODEL.getKey());
        Number temperature = (Number) extras.remove(TEMPERATURE.getKey());
        Object maxTokens = extras.remove(MAX_TOKENS.getKey());
        Object topP = extras.remove("top_p");
        Object stops = extras.remove("stop_sequences");
        if (temperature != null || maxTokens != null || topP != null || stops != null) {
            InferenceConfiguration.Builder inference = InferenceConfiguration.builder();
            if (temperature != null) {
                inference.temperature(temperature.floatValue());
            }
            if (maxTokens != null) {
                inference.maxTokens(ResourceConfiguration.parse(MAX_TOKENS, maxTokens));
            }
            if (topP != null) {
                if (!(topP instanceof Number)) {
                    throw new IllegalArgumentException("top_p: expected a number");
                }
                inference.topP(((Number) topP).floatValue());
            }
            if (stops != null) {
                if (!(stops instanceof List)
                        || ((List<?>) stops)
                                .stream().anyMatch(value -> !(value instanceof String))) {
                    throw new IllegalArgumentException(
                            "stop_sequences: expected a list of strings");
                }
                @SuppressWarnings("unchecked")
                List<String> stopSequences = (List<String>) stops;
                inference.stopSequences(stopSequences);
            }
            requestBuilder.inferenceConfig(inference.build());
        }
        if (!extras.isEmpty()) {
            requestBuilder.additionalModelRequestFields(BedrockChatUtils.toDocument(extras));
        }

        // The feasibility check is shared with the structured-output query rather than restated, so
        // the branch applies whenever the query answers other than INFEASIBLE. Model capability is
        // not asked: a caller that hands this connection a schema has already chosen to send it.
        if (canApplyNativeStructuredOutput(outputSchema, tools, modelParams)) {
            requestBuilder.outputConfig(nativeOutputConfig((Class<?>) outputSchema));
        }

        return requestBuilder.build();
    }

    /**
     * Wraps the schema derived from {@code schemaClass} in the request element Converse reads it
     * from.
     *
     * <p>Converse takes the schema as serialized text rather than as a document, unlike the tool
     * input schema on the same request, so the derived schema is written out here.
     */
    private static OutputConfig nativeOutputConfig(Class<?> schemaClass) {
        return OutputConfig.builder()
                .textFormat(
                        OutputFormat.builder()
                                .type(OutputFormatType.JSON_SCHEMA)
                                .structure(
                                        OutputFormatStructure.builder()
                                                .jsonSchema(
                                                        JsonSchemaDefinition.builder()
                                                                .schema(
                                                                        toNativeSchema(schemaClass)
                                                                                .toString())
                                                                .build())
                                                .build())
                                .build())
                .build();
    }

    // Derives the JSON schema from a POJO class with the shared generator, adding no option. The
    // shared schema declares draft 2020-12, the dialect Bedrock validates a schema against.
    //
    // A Map's value schema is deliberately left underived. Bedrock accepts additionalProperties
    // only as false, and rejects a schema that carries it as a subschema, so typing map values
    // would trade an unconstrained map for a rejected request. A Map field reaches the model as a
    // bare object.
    //
    // A self-referencing class derives its own field as a reference back to the schema root,
    // whatever the shared generator's required check says. Bedrock does not accept a recursive
    // schema and rejects the request before the model runs, so declaring the field Optional does
    // not rescue it; only flattening the recursion does.
    private static JsonNode toNativeSchema(Class<?> schemaClass) {
        return PojoJsonSchemaGenerator.generate(schemaClass);
    }

    @Override
    public void close() throws Exception {
        this.client.close();
    }
}
