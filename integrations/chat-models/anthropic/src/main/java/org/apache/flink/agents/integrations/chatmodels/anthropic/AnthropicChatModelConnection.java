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
package org.apache.flink.agents.integrations.chatmodels.anthropic;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.Timeout;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.Model;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.victools.jsonschema.generator.Option;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agents.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agents.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.utils.StringValidationUtils;
import org.apache.flink.agents.integrations.chatmodels.common.PojoJsonSchemaGenerator;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicConnectionConfiguration.API_KEY;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicConnectionConfiguration.BASE_URL;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicConnectionConfiguration.DEFAULT_HEADERS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicConnectionConfiguration.MAX_RETRIES;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicConnectionConfiguration.TIMEOUT;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.ADDITIONAL_KWARGS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.EFFORT;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MAX_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MODEL;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.STOP_SEQUENCES;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.STRICT_TOOLS;

/**
 * A chat model integration for the Anthropic Chat service using the official Java SDK.
 *
 * <p>See {@link AnthropicConnectionConfiguration} for credentials, headers, timeouts and SDK
 * retries.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * public class MyAgent extends Agent {
 *   @ChatModelConnection
 *   public static ResourceDescriptor anthropic() {
 *     return ResourceDescriptor.Builder.newBuilder(AnthropicChatModelConnection.class.getName())
 *             .addInitialArgument("api_key", System.getenv("ANTHROPIC_API_KEY"))
 *             .addInitialArgument("timeout", Duration.ofSeconds(120))
 *             .addInitialArgument("max_retries", 3)
 *             .build();
 *   }
 * }
 * }</pre>
 */
public class AnthropicChatModelConnection extends BaseChatModelConnection {

    private final AnthropicClient client;

    public AnthropicChatModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);

        AnthropicConnectionConfiguration config =
                AnthropicConnectionConfiguration.fromArguments(descriptor.getInitialArguments());
        AnthropicOkHttpClient.Builder builder =
                AnthropicOkHttpClient.builder().apiKey(config.get(API_KEY));
        String baseUrl = config.get(BASE_URL);
        if (baseUrl != null) {
            builder.baseUrl(baseUrl);
        }
        Map<String, String> headers = config.get(DEFAULT_HEADERS);
        if (headers != null) {
            headers.forEach(builder::replaceHeaders);
        }
        Duration timeout = config.get(TIMEOUT);
        if (timeout != null) {
            builder.timeout(sdkTimeout(timeout));
        }
        Integer maxRetries = config.get(MAX_RETRIES);
        if (maxRetries != null) {
            builder.maxRetries(maxRetries);
        }
        this.client = builder.build();
    }

    private static Timeout sdkTimeout(Duration timeout) {
        // Avoid turning a positive sub-millisecond timeout into an unlimited timeout.
        long millis = timeout.toMillis();
        if (timeout.getNano() % 1_000_000 != 0) {
            millis++;
        }
        Duration sdkTimeout = Duration.ofMillis(millis);
        return Timeout.builder()
                .connect(sdkTimeout)
                .read(sdkTimeout)
                .write(sdkTimeout)
                .request(sdkTimeout)
                .build();
    }

    @Override
    public void close() {
        this.client.close();
    }

    // Models Anthropic documents native structured-output support for. Source of truth:
    // https://platform.claude.com/docs/en/build-with-claude/structured-outputs
    //
    // The documented rule is generational rather than a per-snapshot list: structured outputs are
    // generally available for Claude 4.5 and later models, and for Claude Mythos Preview. Names
    // from the 4.6 generation onward carry no date and are pinned, so the name is itself the
    // snapshot and is matched exactly.
    //
    // The three 4.5-generation names are aliases that front a dated snapshot, so a request may
    // carry either the alias or the snapshot behind it and both have to match. Those match the
    // alias itself or a name continuing with a "-" separator, which covers
    // claude-sonnet-4-5-20250929. A name that extends the alias without that separator is a
    // different minor version and is capable only if the exact set names it. The alias also has
    // to retain the minor version: "claude-opus-4" would capture claude-opus-4-1-20250805, which
    // predates the cutoff and is not capable.
    //
    // A name outside both sets reports not-capable, which the structured-output query reports as
    // FEASIBLE rather than NATIVE_RECOMMENDED.
    private static final Set<String> NATIVE_STRUCTURED_OUTPUT_MODELS =
            Set.of(
                    "claude-opus-4-6",
                    "claude-opus-4-7",
                    "claude-opus-4-8",
                    "claude-opus-5",
                    "claude-sonnet-4-6",
                    "claude-sonnet-5",
                    "claude-fable-5",
                    "claude-mythos-5",
                    "claude-mythos-preview");

    private static final Set<String> NATIVE_STRUCTURED_OUTPUT_ALIAS_PREFIXES =
            Set.of("claude-opus-4-5", "claude-sonnet-4-5", "claude-haiku-4-5");

    @Override
    protected NativeStructuredOutputSupport supportsNativeStructuredOutput(
            Object outputSchema,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> modelParams) {
        Map<String, Object> extras = modelParams == null ? Map.of() : additionalKwargs(modelParams);
        if (!canApplyNativeStructuredOutput(
                outputSchema, AnthropicSetupConfiguration.outputConfig(extras))) {
            return NativeStructuredOutputSupport.INFEASIBLE;
        }
        return modelSupportsNativeStructuredOutput(effectiveModelFor(modelParams))
                ? NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                : NativeStructuredOutputSupport.FEASIBLE;
    }

    /**
     * Whether Anthropic documents native structured-output support for {@code effectiveModel}.
     *
     * <p>See the allowlists above for the source of truth and for why a 4.5-generation alias also
     * matches the dated snapshot behind it while every other name is matched exactly. An
     * unrecognized name reports {@code false}. The answer shapes only the structured-output query;
     * the request carries a schema it is handed whatever this reports.
     *
     * <p>Reads no instance state, so capability stays answerable independently of how the
     * connection was configured.
     */
    private boolean modelSupportsNativeStructuredOutput(String effectiveModel) {
        // Load-bearing: the allowlist is an immutable Set, whose contains(null) throws rather than
        // reporting absence.
        if (effectiveModel == null) {
            return false;
        }
        return NATIVE_STRUCTURED_OUTPUT_MODELS.contains(effectiveModel)
                || NATIVE_STRUCTURED_OUTPUT_ALIAS_PREFIXES.stream()
                        .anyMatch(
                                prefix ->
                                        effectiveModel.equals(prefix)
                                                || effectiveModel.startsWith(prefix + "-"));
    }

    /** The request model, or null when the capability query does not name a valid model. */
    private String effectiveModelFor(Map<String, Object> modelParams) {
        Object model = modelParams != null ? modelParams.get(MODEL.getKey()) : null;
        return model instanceof String && !((String) model).isBlank() ? (String) model : null;
    }

    /** Only an explicit format conflicts with the schema. Effort shares the same output_config. */
    private static boolean canApplyNativeStructuredOutput(
            Object outputSchema, Map<String, Object> outputConfig) {
        return outputSchema instanceof Class
                && !outputConfig.containsKey("format")
                && canDescribeNatively((Class<?>) outputSchema);
    }

    // The native schema closes every object it describes, as structured outputs require. A Map's
    // keys are not known in advance, and a Jackson JsonNode holds any JSON value, which the
    // generator describes as an object. Closed, either admits only {}, so a model held to the
    // schema returns that and the data is lost.
    private static final Option[] NATIVE_SCHEMA_OPTIONS = {
        Option.FORBIDDEN_ADDITIONAL_PROPERTIES_BY_DEFAULT
    };

    private static final List<Class<?>> TYPES_WITHOUT_NATIVE_FORM =
            List.of(Map.class, JsonNode.class);

    /**
     * Whether the native {@code output_config} can state {@code schemaClass}'s contract, which it
     * cannot once the schema reaches a {@code Map} or a {@code JsonNode}.
     */
    private static boolean canDescribeNatively(Class<?> schemaClass) {
        return !PojoJsonSchemaGenerator.reachesAny(
                schemaClass, TYPES_WITHOUT_NATIVE_FORM, NATIVE_SCHEMA_OPTIONS);
    }

    /**
     * Derives the native {@code output_config.format} for a POJO output schema class.
     *
     * <p>The schema comes from the shared generator rather than the SDK's typed {@code
     * outputConfig(Class)} builder, whose schema lists an annotated enum constant by its Java name,
     * a value the response then fails to deserialize from. It lists every property as required and
     * forbids additional properties, as the schema that builder derives does.
     */
    private static JsonOutputFormat toNativeFormat(Class<?> schemaClass) {
        Map<String, JsonValue> schema = new LinkedHashMap<>();
        PojoJsonSchemaGenerator.generateAllRequired(schemaClass, NATIVE_SCHEMA_OPTIONS)
                .fields()
                .forEachRemaining(
                        member ->
                                schema.put(
                                        member.getKey(),
                                        JsonValue.fromJsonNode(member.getValue())));
        return JsonOutputFormat.builder()
                .schema(JsonOutputFormat.Schema.builder().additionalProperties(schema).build())
                .build();
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> modelParams) {
        return chat(messages, tools, modelParams, null);
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        try {
            MessageCreateParams request = buildRequest(messages, tools, modelParams, outputSchema);
            Message response = client.messages().create(request);
            return AnthropicChatUtils.convertResponse(response, request.model().asString());
        } catch (UnsupportedContentBlockException e) {
            // Unchanged, so callers can catch it by type; other build failures stay wrapped.
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to call Anthropic messages API.", e);
        }
    }

    private static <T> T requestOption(ResourceOption<T> option, Map<String, Object> arguments) {
        return arguments.containsKey(option.getKey())
                ? ResourceConfiguration.parse(option, arguments.get(option.getKey()))
                : null;
    }

    /** Prefer dedicated options and remove the corresponding raw field before serialization. */
    private static <T> T optionWithFallback(
            ResourceOption<T> option, Map<String, Object> modelParams, Map<String, Object> extras) {
        T value = requestOption(option, modelParams);
        Object fallback = extras.remove(option.getKey());
        return value == null && fallback != null
                ? ResourceConfiguration.parse(option, fallback)
                : value;
    }

    private static Map<String, Object> additionalKwargs(Map<String, Object> modelParams) {
        Map<String, Object> kwargs = requestOption(ADDITIONAL_KWARGS, modelParams);
        if (kwargs == null) {
            return Map.of();
        }
        AnthropicSetupConfiguration.validateAdditionalKwargs(kwargs);
        return kwargs;
    }

    MessageCreateParams buildRequest(
            List<ChatMessage> messages,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> rawModelParams,
            Object outputSchema) {
        Map<String, Object> modelParams = rawModelParams != null ? rawModelParams : Map.of();

        String modelName =
                StringValidationUtils.requireNonBlank(
                        modelParams.get(MODEL.getKey()), MODEL.getKey());

        List<TextBlockParam> systemBlocks = AnthropicChatUtils.extractSystemMessages(messages);

        List<MessageParam> anthropicMessages =
                messages.stream()
                        .filter(m -> m.getRole() != MessageRole.SYSTEM)
                        .map(AnthropicChatUtils::convertToAnthropicMessage)
                        .collect(Collectors.toList());

        MessageCreateParams.Builder builder =
                MessageCreateParams.builder()
                        .model(Model.of(modelName))
                        .messages(anthropicMessages);

        if (!systemBlocks.isEmpty()) {
            builder.systemOfTextBlockParams(systemBlocks);
        }

        boolean strictToolsEnabled = Boolean.TRUE.equals(requestOption(STRICT_TOOLS, modelParams));

        if (tools != null && !tools.isEmpty()) {
            for (Tool tool : AnthropicChatUtils.convertTools(tools, strictToolsEnabled)) {
                builder.addTool(tool);
            }
        }

        Long maxTokens = requestOption(MAX_TOKENS, modelParams);
        if (maxTokens != null) {
            builder.maxTokens(maxTokens);
        }

        if (modelParams.containsKey("json_prefill")) {
            throw new IllegalArgumentException("json_prefill is no longer supported.");
        }

        Map<String, Object> extras = new LinkedHashMap<>(additionalKwargs(modelParams));
        List<String> stops = optionWithFallback(STOP_SEQUENCES, modelParams, extras);
        if (stops != null) {
            AnthropicSetupConfiguration.validateStopSequences(stops, STOP_SEQUENCES.getKey());
            builder.stopSequences(stops);
        }
        String effort = optionWithFallback(EFFORT, modelParams, extras);
        Map<String, Object> outputConfig = AnthropicSetupConfiguration.outputConfig(extras);
        applyOutputConfig(builder, outputSchema, outputConfig, effort);
        extras.remove("output_config");

        extras.forEach(
                (key, value) ->
                        builder.putAdditionalBodyProperty(
                                key, AnthropicChatUtils.toJsonValue(value)));
        return builder.build();
    }

    private static void applyOutputConfig(
            MessageCreateParams.Builder builder,
            Object outputSchema,
            Map<String, Object> supplied,
            String effort) {
        boolean deriveFormat = canApplyNativeStructuredOutput(outputSchema, supplied);
        if (!deriveFormat && supplied.isEmpty() && effort == null) {
            return;
        }

        // The SDK writes additional body fields separately. Sending a second output_config
        // there would shadow the generated format on the wire.
        OutputConfig.Builder config = OutputConfig.builder();
        if (deriveFormat) {
            config.format(toNativeFormat((Class<?>) outputSchema));
        }
        if (effort != null) {
            config.effort(OutputConfig.Effort.of(effort));
        }
        supplied.forEach(
                (key, value) -> {
                    if (effort == null || !EFFORT.getKey().equals(key)) {
                        config.putAdditionalProperty(key, AnthropicChatUtils.toJsonValue(value));
                    }
                });
        builder.outputConfig(config.build());
    }
}
