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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicConnectionConfiguration.API_KEY;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicConnectionConfiguration.MAX_RETRIES;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicConnectionConfiguration.TIMEOUT;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.ADDITIONAL_KWARGS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.JSON_PREFILL;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MAX_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.MODEL;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.STRICT_TOOLS;
import static org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicSetupConfiguration.TEMPERATURE;

/**
 * A chat model integration for the Anthropic Chat service using the official Java SDK.
 *
 * <p>See {@link AnthropicConnectionConfiguration} for credentials, timeouts and SDK retries.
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

    private static final Logger LOG = LoggerFactory.getLogger(AnthropicChatModelConnection.class);

    private final AnthropicClient client;

    public AnthropicChatModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);

        AnthropicConnectionConfiguration config =
                AnthropicConnectionConfiguration.fromArguments(descriptor.getInitialArguments());
        AnthropicOkHttpClient.Builder builder =
                AnthropicOkHttpClient.builder().apiKey(config.get(API_KEY));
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
        if (!canApplyNativeStructuredOutput(outputSchema, tools, modelParams)) {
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

    /**
     * Whether a request built from these inputs would carry a derived {@code output_config}, the
     * effective model's capability aside.
     *
     * <p>Two conditions. Only a POJO {@link Class} has a native translation here, and only one
     * whose schema reaches no {@code Map} or {@code JsonNode}: the native schema closes every
     * object, so the model could return only {@code {}} for one. A {@code RowTypeInfo} wrapped in
     * {@code OutputSchema}, or any other form, has none. And a caller-supplied {@code
     * output_config} wins: it is the caller being explicit about the exact parameter the native
     * branch writes, so the schema falls back to prompt engineering rather than the two competing
     * on one request.
     *
     * <p>The tools are not read; a bound tool does not stop this connection sending a schema.
     *
     * @param outputSchema the schema the request would carry, or null for an unconstrained request
     * @param tools not read
     * @param modelParams read for a caller-supplied {@code output_config} under {@code
     *     additional_kwargs}.
     * @return true if {@code outputSchema} is a POJO {@link Class} that reaches no {@code Map} or
     *     {@code JsonNode} and the caller supplied no {@code output_config} of its own
     */
    private boolean canApplyNativeStructuredOutput(
            Object outputSchema,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> modelParams) {
        return outputSchema instanceof Class
                && !carriesCallerOutputConfig(modelParams)
                && canDescribeNatively((Class<?>) outputSchema);
    }

    /**
     * Whether the caller set an {@code output_config} of its own under {@code additional_kwargs}.
     *
     * <p>Shared by the feasibility query and the JSON prefill decision so the two cannot disagree
     * about what the caller supplied. Reads the parameters as they arrived.
     */
    private static boolean carriesCallerOutputConfig(Map<String, Object> modelParams) {
        Object additionalKwargs =
                modelParams == null ? null : modelParams.get(ADDITIONAL_KWARGS.getKey());
        return additionalKwargs instanceof Map
                && ((Map<?, ?>) additionalKwargs).containsKey("output_config");
    }

    // Models Anthropic documents as rejecting assistant-message prefilling. Source of truth:
    // https://platform.claude.com/docs/en/build-with-claude/working-with-messages#putting-words-in-claudes-mouth
    //
    // Prefilling is not supported from the Claude 4.6 generation onward, nor on Claude Mythos
    // Preview, Claude Fable 5 or Claude Mythos 5; a request that prefills one of them is answered
    // with a 400 rather than a completion. Anthropic publishes no programmatic signal for prefill
    // support the way it does for structured outputs, so the rule has to be a maintained list of
    // names. Those names carry no date and are pinned, so the name is itself the snapshot and is
    // matched exactly, and a name outside the list is treated as accepting the prefill.
    //
    // Kept in its own storage rather than derived from the structured-output allowlists above,
    // whose contents it currently coincides with. The two encode different documented boundaries:
    // structured output starts at the 4.5 generation while prefill rejection starts at 4.6, so the
    // three 4.5-generation names are structured-output capable and still accept a prefill. Sharing
    // one list would hold only until a model moves one boundary without moving the other.
    private static final Set<String> PREFILL_UNSUPPORTED_MODELS =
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

    /**
     * Whether {@code effectiveModel} accepts the prefilled assistant {@code "{"} message.
     *
     * <p>See the list above for the source of truth and for why it is matched exactly and kept
     * apart from the structured-output allowlists. An unrecognized name reports {@code true}, which
     * matches the documented rule: prefilling is the long-standing behaviour and only the listed
     * names withdraw it. A rejecting model this list has not caught up with is therefore prefilled
     * and answered with a 400.
     */
    static boolean supportsJsonPrefill(String effectiveModel) {
        // Load-bearing: the list is an immutable Set, whose contains(null) throws rather than
        // reporting absence.
        if (effectiveModel == null) {
            return true;
        }
        return !PREFILL_UNSUPPORTED_MODELS.contains(effectiveModel);
    }

    // Models that reject a non-default sampling parameter. Source of truth:
    // https://platform.claude.com/docs/en/about-claude/models/migration-guide
    //
    // The documented rule is that setting temperature, top_p or top_k to any non-default value on
    // Claude Opus 4.7 or later returns a 400, and the Claude Sonnet 5 release notes carry the same
    // rule for the Sonnet line while stating it is new for Sonnet-class models. Sending the
    // provider default, or omitting the parameter, stays acceptable on every model, so the way to
    // honour this is to drop the parameter rather than to substitute a value.
    //
    // This is the third boundary encoded in this class and it lines up with neither of the others.
    // Structured output starts at the 4.5 generation and prefill rejection at 4.6, while sampling
    // rejection starts at 4.7. Claude 4.6 therefore rejects a prefill while still accepting a
    // temperature, so the prefill list above cannot be reused here even though the two overlap.
    //
    // Claude Fable 5, Claude Mythos 5 and Claude Mythos Preview are listed without a matching
    // sentence in the migration guide. That guide records each release's deltas, and these models
    // succeed Claude Opus 4.8, which already rejects sampling parameters, so there was no delta to
    // record. They are treated as rejecting because they inherit the constraint, not because a
    // release note restates it.
    private static final Set<String> SAMPLING_UNSUPPORTED_MODELS =
            Set.of(
                    "claude-opus-4-7",
                    "claude-opus-4-8",
                    "claude-opus-5",
                    "claude-sonnet-5",
                    "claude-fable-5",
                    "claude-mythos-5",
                    "claude-mythos-preview");

    // The {model name, parameter name} pairs already reported through the warning in
    // sendSamplingParam, so a rejected sampling parameter is surfaced once per model and parameter
    // instead of on every request. The parameter belongs in the key because a model withdraws three
    // of them at once: keying on the name alone would report whichever was dropped first and leave
    // every later one silent.
    private static final Set<List<String>> SAMPLING_WARNED_PARAMS = ConcurrentHashMap.newKeySet();

    /**
     * Whether {@code effectiveModel} accepts non-default sampling parameters, meaning {@code
     * temperature}, {@code top_p} and {@code top_k}.
     *
     * <p>See the list above for the source of truth and for why it is kept apart from the prefill
     * and structured-output lists. An unrecognized name reports {@code true}, matching the
     * documented rule: sampling parameters are the long-standing behaviour and only the listed
     * names withdraw them. That default carries the same cost as {@link #supportsJsonPrefill}: a
     * rejecting model this list has not caught up with is sent a sampling parameter and answered
     * with a 400.
     */
    static boolean supportsSamplingParams(String effectiveModel) {
        // Load-bearing: the list is an immutable Set, whose contains(null) throws rather than
        // reporting absence.
        if (effectiveModel == null) {
            return true;
        }
        return !SAMPLING_UNSUPPORTED_MODELS.contains(effectiveModel);
    }

    /**
     * Whether the sampling parameter {@code param}, carrying {@code value}, may be put on a request
     * for {@code effectiveModel}, warning the first time it may not.
     *
     * <p>A rejected parameter is dropped rather than clamped: the provider accepts an omitted
     * parameter but answers a non-default one with a 400, and substituting the provider default
     * would quietly change sampling behaviour instead of leaving it to the provider.
     */
    private static boolean sendSamplingParam(String effectiveModel, String param, Object value) {
        if (supportsSamplingParams(effectiveModel)) {
            return true;
        }
        samplingWarning(effectiveModel, param, value).ifPresent(LOG::warn);
        return false;
    }

    /**
     * The warning owed for dropping {@code param}, which carried {@code value}, on {@code
     * effectiveModel}: the message on the first call for that model and parameter, and empty on
     * every call after.
     *
     * <p>The message is owed against the pair rather than against the model name alone. A model
     * withdraws three sampling parameters at once, so a debt held against the name would be settled
     * by whichever parameter happened to be dropped first, leaving every later one dropped in
     * silence.
     *
     * <p>Building the message here rather than at the call site keeps it on the same side of the
     * once-per-pair decision as the decision itself, so there is no arrangement of the caller that
     * reports a parameter on every request.
     *
     * <p>{@code effectiveModel} must not be null, which holds because only a name on the list above
     * ever reaches this method.
     */
    static Optional<String> samplingWarning(String effectiveModel, String param, Object value) {
        if (!SAMPLING_WARNED_PARAMS.add(List.of(effectiveModel, param))) {
            return Optional.empty();
        }
        return Optional.of(
                String.format(
                        "Model %s rejects non-default sampling parameters, so the configured %s %s"
                                + " was not sent. Steer the model through its prompt instead.",
                        effectiveModel, param, value));
    }

    /**
     * The temperature a request would carry, given the top-level {@code temperature} and an {@code
     * additional_kwargs} map that may hold one of its own.
     *
     * <p>The map wins when it holds a {@link Number} under that key: an entry naming the parameter
     * outright is the more specific setting, so it takes the top-level parameter's place. An absent
     * key, or one holding anything other than a {@link Number}, leaves {@code topLevel} in place,
     * because such a value reaches the request by neither route.
     *
     * <p>Resolving here rather than gating each route separately is what keeps the
     * dropped-parameter warning honest. That warning is owed once per model and parameter, so
     * gating the top-level value first would spend the one report on a value the map was about to
     * override, naming a setting that was never going to be sent.
     */
    static Object effectiveTemperature(Object topLevel, Map<String, Object> additionalKwargs) {
        if (additionalKwargs == null) {
            return topLevel;
        }
        Object override = additionalKwargs.get(TEMPERATURE.getKey());
        return override instanceof Number ? override : topLevel;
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
     * Derives the native {@code output_config} for a POJO output schema class.
     *
     * <p>The schema comes from the shared generator rather than the SDK's typed {@code
     * outputConfig(Class)} builder, whose schema lists an annotated enum constant by its Java name,
     * a value the response then fails to deserialize from. It lists every property as required and
     * forbids additional properties, as the schema that builder derives does.
     */
    private static OutputConfig toNativeOutputConfig(Class<?> schemaClass) {
        Map<String, JsonValue> schema = new LinkedHashMap<>();
        PojoJsonSchemaGenerator.generateAllRequired(schemaClass, NATIVE_SCHEMA_OPTIONS)
                .fields()
                .forEachRemaining(
                        member ->
                                schema.put(
                                        member.getKey(),
                                        JsonValue.fromJsonNode(member.getValue())));
        return OutputConfig.builder()
                .format(
                        JsonOutputFormat.builder()
                                .schema(
                                        JsonOutputFormat.Schema.builder()
                                                .additionalProperties(schema)
                                                .build())
                                .build())
                .build();
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> modelParams) {
        return chat(messages, tools, modelParams, null);
    }

    /**
     * Translates {@code outputSchema} into Anthropic's native {@code output_config.format} when it
     * is a POJO {@link Class} and the caller has not already supplied its own {@code
     * output_config}, whatever the effective model. Any other combination sends no derived schema,
     * so the request carries only the output configuration the caller supplied, if any.
     *
     * <p>A request that ends up carrying an {@code output_config} — whether derived here or
     * supplied by the caller — also suppresses the {@code json_prefill} parameter, since Anthropic
     * documents message prefilling as incompatible with structured outputs.
     */
    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        try {
            BuiltRequest built = buildRequest(messages, tools, modelParams, outputSchema);
            Message response = client.messages().create(built.params);
            ChatResult result = convertResponse(built, response);

            return result;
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

    /**
     * Builds the request and reports the JSON prefill decision it made.
     *
     * <p>Whether the prefilled assistant {@code "{"} message was appended cannot be recomputed from
     * the request alone, and {@link #convertResponse} must know it to reconstruct the full JSON
     * document. Deciding once here and carrying the answer out keeps the request and the response
     * conversion from disagreeing.
     */
    BuiltRequest buildRequest(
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

        // Handle strict tools - enables structured outputs for tool use
        boolean strictToolsEnabled = Boolean.TRUE.equals(requestOption(STRICT_TOOLS, modelParams));

        if (tools != null && !tools.isEmpty()) {
            for (Tool tool : AnthropicChatUtils.convertTools(tools, strictToolsEnabled)) {
                builder.addTool(tool);
            }
        }

        // Add beta header for strict tool use
        // https://platform.claude.com/docs/en/build-with-claude/structured-outputs#strict-tool-use
        if (strictToolsEnabled) {
            builder.putAdditionalHeader("anthropic-beta", "structured-outputs-2025-11-13");
        }

        Long maxTokens = requestOption(MAX_TOKENS, modelParams);
        if (maxTokens != null) {
            builder.maxTokens(maxTokens);
        }

        Map<String, Object> additionalKwargs = requestOption(ADDITIONAL_KWARGS, modelParams);
        if (additionalKwargs != null) {
            AnthropicSetupConfiguration.validateAdditionalKwargs(additionalKwargs);
        }
        Object topLevel = modelParams.get(TEMPERATURE.getKey());
        if (topLevel instanceof Number) {
            // Preserve the original value for the once-per-model sampling warning.
            TEMPERATURE.validate(((Number) topLevel).doubleValue());
        } else {
            topLevel = requestOption(TEMPERATURE, modelParams);
        }
        Object temperature = effectiveTemperature(topLevel, additionalKwargs);
        if (temperature != null
                && sendSamplingParam(modelName, TEMPERATURE.getKey(), temperature)) {
            builder.temperature(((Number) temperature).doubleValue());
        }

        if (additionalKwargs != null) {
            applyAdditionalKwargs(builder, additionalKwargs, modelName);
        }

        // A caller can supply output_config even without an output schema.
        boolean callerSuppliedOutputConfig = carriesCallerOutputConfig(modelParams);

        // Native structured output applies only for a POJO Class schema; a RowTypeInfo (wrapped in
        // OutputSchema) carries no derived output_config. A caller-supplied output_config is the
        // caller being explicit about the exact parameter this branch writes, so it wins and no
        // derived one is added rather than the two competing on the same request.
        //
        // The branch is exactly the query's feasibility test, so it applies whenever the query
        // answers other than INFEASIBLE. Model capability is not asked: a caller that hands this
        // connection a schema has already chosen to send it.
        boolean nativeSchemaApplied = false;
        if (canApplyNativeStructuredOutput(outputSchema, tools, modelParams)) {
            builder.outputConfig(toNativeOutputConfig((Class<?>) outputSchema));
            nativeSchemaApplied = true;
        }

        // JSON prefill appends a prefilled assistant "{" message to steer the model into emitting a
        // JSON document. It applies only when the request carries none of three features:
        //   - tool use, because the prefill forces JSON text instead of native tool_use blocks;
        //   - structured outputs, which Anthropic documents as incompatible with message prefilling
        //     — output_config already has the provider enforcing the very document the prefill
        //     exists to coax out of the model;
        //   - a model that rejects prefilling outright, which answers with a 400 rather than a
        //     completion.
        // The output_config test covers both ways one can reach the request: derived from
        // outputSchema above, or supplied by the caller through additional_kwargs. It keys on what
        // the request ends up carrying rather than on what was supplied, so a schema that could not
        // be sent natively keeps the prefill its prompt-engineering fallback depends on — unless
        // the caller supplied an output_config of its own.
        Boolean jsonPrefill = requestOption(JSON_PREFILL, modelParams);
        boolean hasToolsInRequest = tools != null && !tools.isEmpty();
        boolean requestCarriesOutputConfig = nativeSchemaApplied || callerSuppliedOutputConfig;
        boolean jsonPrefillApplied =
                Boolean.TRUE.equals(jsonPrefill)
                        && !hasToolsInRequest
                        && !requestCarriesOutputConfig
                        && supportsJsonPrefill(modelName);
        if (jsonPrefillApplied) {
            anthropicMessages.add(
                    MessageParam.builder().role(MessageParam.Role.ASSISTANT).content("{").build());
            // The builder copies the list it is given, so appending to the local list after the
            // earlier messages(...) call is not enough - the list has to be handed over again.
            builder.messages(anthropicMessages);
        }

        return new BuiltRequest(builder.build(), jsonPrefillApplied);
    }

    /** A built request together with the JSON prefill decision applied while building it. */
    static final class BuiltRequest {
        final MessageCreateParams params;
        final boolean jsonPrefillApplied;

        BuiltRequest(MessageCreateParams params, boolean jsonPrefillApplied) {
            this.params = params;
            this.jsonPrefillApplied = jsonPrefillApplied;
        }
    }

    ChatResult convertResponse(BuiltRequest built, Message response) {
        return AnthropicChatUtils.convertResponse(
                response, built.params.model().asString(), built.jsonPrefillApplied);
    }

    private void applyAdditionalKwargs(
            MessageCreateParams.Builder builder, Map<String, Object> kwargs, String modelName) {
        for (Map.Entry<String, Object> entry : kwargs.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();

            switch (key) {
                case "top_k":
                    if (value instanceof Number && sendSamplingParam(modelName, key, value)) {
                        builder.topK(((Number) value).longValue());
                    }
                    break;
                case "top_p":
                    if (value instanceof Number && sendSamplingParam(modelName, key, value)) {
                        builder.topP(((Number) value).doubleValue());
                    }
                    break;
                case "temperature":
                    // Resolved against the top-level "temperature" by effectiveTemperature and
                    // gated before this map is applied, so there is nothing left to do with it
                    // here. The case still has to exist: without a label of its own the key falls
                    // to the default branch and goes onto the body as a raw property, ungated,
                    // which the models that withdraw sampling parameters answer with a 400.
                    break;
                case "stop_sequences":
                    if (value instanceof List) {
                        @SuppressWarnings("unchecked")
                        List<String> stopSequences = (List<String>) value;
                        builder.stopSequences(stopSequences);
                    }
                    break;
                default:
                    builder.putAdditionalBodyProperty(key, AnthropicChatUtils.toJsonValue(value));
                    break;
            }
        }
    }
}
