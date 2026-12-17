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
package org.apache.flink.agents.integrations.chatmodels.gemini;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.victools.jsonschema.generator.Option;
import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TokenUsage;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiConnectionConfiguration.API_KEY;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiConnectionConfiguration.BASE_URL;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiConnectionConfiguration.LOCATION;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiConnectionConfiguration.MAX_RETRIES;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiConnectionConfiguration.PROJECT;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiConnectionConfiguration.TIMEOUT;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiConnectionConfiguration.VERTEX_AI;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiSetupConfiguration.ADDITIONAL_KWARGS;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiSetupConfiguration.MAX_OUTPUT_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiSetupConfiguration.MODEL;
import static org.apache.flink.agents.integrations.chatmodels.gemini.GeminiSetupConfiguration.TEMPERATURE;

/**
 * A chat model integration for the Google Gemini {@code generateContent} API using the official
 * google-genai Java SDK.
 *
 * <p>The native Gemini protocol differs from the OpenAI-compatible shape in a few places this
 * module handles directly:
 *
 * <ul>
 *   <li>System messages are passed as a separate {@code systemInstruction}, not a system role.
 *   <li>Conversation roles are {@code user} and {@code model} (assistant maps to {@code model}).
 *   <li>Tool calls are returned as {@code functionCall} parts carrying a native {@code id} (there
 *       is no separate {@code tool_call_id}); tool results are sent back as {@code
 *       functionResponse} parts inside a {@code user} turn.
 * </ul>
 *
 * <p>See {@link GeminiConnectionConfiguration} for Developer API and Vertex AI options. Configure
 * the model on {@link GeminiChatModelSetup} or supply it on each direct call.
 *
 * <pre>{@code
 * @ChatModelConnection
 * public static ResourceDescriptor geminiConnection() {
 *     return ResourceDescriptor.Builder.newBuilder(GeminiChatModelConnection.class.getName())
 *             .addInitialArgument("api_key", System.getenv("GEMINI_API_KEY"))
 *             .build();
 * }
 * }</pre>
 */
public class GeminiChatModelConnection extends BaseChatModelConnection {

    private static final Logger LOG = LoggerFactory.getLogger(GeminiChatModelConnection.class);

    // Models for which Google documents native structured output.
    // Source of truth: each model's Capabilities row at
    // https://ai.google.dev/gemini-api/docs/models
    //
    // Google added JSON Schema support to every actively supported Gemini model, and every model
    // predating that rollout has since been shut down, so the whole live text family is matched by
    // the family prefix rather than enumerated. A new Flash generation has shipped roughly monthly,
    // so an enumerated list would report not-capable for models that do work.
    //
    // Capability splits by output modality, not by generation: the image, speech, audio, Live,
    // transcription, video and embedding variants share the family prefix but expose no schema
    // parameter, so a modality marker is checked first and wins over the prefix. The markers also
    // cover gemini-2.5-flash-image, whose published capability row claims support that the service
    // rejects.
    //
    // A name outside the family, a Gemma model served by the same endpoint, a tuned model, or a
    // path-qualified form such as models/gemini-2.5-flash, reports not-capable, which the
    // structured-output query reports as FEASIBLE rather than NATIVE_RECOMMENDED.
    private static final String NATIVE_STRUCTURED_OUTPUT_FAMILY_PREFIX = "gemini-";
    private static final Set<String> NON_TEXT_MODALITY_MARKERS =
            Set.of("-image", "-tts", "-audio", "-live", "-transcribe", "-embedding", "-omni");

    private final Client client;

    public GeminiChatModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);

        GeminiConnectionConfiguration config =
                GeminiConnectionConfiguration.fromArguments(descriptor.getInitialArguments());
        boolean useVertex = config.get(VERTEX_AI);
        // Select the declared backend even when an SDK environment variable selects the other one.
        Client.Builder builder = Client.builder().vertexAI(useVertex);
        if (useVertex) {
            if (config.get(PROJECT) != null) {
                builder.project(config.get(PROJECT));
            }
            if (config.get(LOCATION) != null) {
                builder.location(config.get(LOCATION));
            }
        } else {
            // The SDK requires a key even when the proxy injects the real credential.
            String apiKey = config.get(API_KEY);
            builder.apiKey(apiKey == null ? "proxy-injected" : apiKey);
        }

        String baseUrl = config.get(BASE_URL);
        Integer timeout = config.get(TIMEOUT);
        Integer maxRetries = config.get(MAX_RETRIES);
        if (baseUrl != null || timeout != null || maxRetries != null) {
            HttpOptions.Builder options = HttpOptions.builder();
            if (baseUrl != null) {
                options.baseUrl(baseUrl);
            }
            if (timeout != null) {
                options.timeout(timeout);
            }
            if (maxRetries != null) {
                // The SDK counts the initial request as an attempt.
                options.retryOptions(HttpRetryOptions.builder().attempts(maxRetries + 1));
            }
            builder.httpOptions(options.build());
        }
        this.client = builder.build();
    }

    @Override
    public void close() {
        this.client.close();
    }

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
     * Whether Google documents native structured output for {@code effectiveModel}.
     *
     * <p>A {@code true} means the model is one Google documents as accepting a native {@code
     * responseJsonSchema}. The answer shapes only the structured-output query; the config carries a
     * schema it is handed whatever this reports. What a capable model buys is structural
     * conformance: the response is syntactically valid JSON whose object shape, key set and value
     * types follow the schema as the service interpreted it.
     *
     * <p>It does not buy conformance to every constraint the schema expresses. Gemini supports a
     * subset of JSON Schema and ignores the keywords outside that subset, server-side, without
     * reporting which. A {@code pattern}, {@code minLength}, {@code maxLength}, {@code
     * minProperties} or {@code maxProperties} in a derived schema is accepted by the request and
     * has no effect on the response, so well-formed JSON of the right shape is not evidence that
     * every declared constraint held. It does not buy semantically correct values either.
     *
     * <p>Capability is read from the model name alone, so a Gemini model released after this was
     * written is treated as capable. One that turns out not to support structured output fails at
     * the provider with {@code 400 INVALID_ARGUMENT}, "JSON mode is not enabled for this model",
     * rather than degrading quietly. A name outside the family, a Gemma model on the same endpoint,
     * a tuned model, or the path-qualified {@code models/gemini-2.5-flash} form the SDK also
     * accepts, reports not-capable.
     */
    private boolean modelSupportsNativeStructuredOutput(String effectiveModel) {
        if (effectiveModel == null || effectiveModel.isBlank()) {
            return false;
        }
        if (NON_TEXT_MODALITY_MARKERS.stream().anyMatch(effectiveModel::contains)) {
            return false;
        }
        return effectiveModel.startsWith(NATIVE_STRUCTURED_OUTPUT_FAMILY_PREFIX)
                && effectiveModel.length() > NATIVE_STRUCTURED_OUTPUT_FAMILY_PREFIX.length();
    }

    /** The request model, or null when the capability query does not name a valid model. */
    private String effectiveModelFor(Map<String, Object> modelParams) {
        Object model = modelParams != null ? modelParams.get(MODEL.getKey()) : null;
        return model instanceof String && !((String) model).isBlank() ? (String) model : null;
    }

    /**
     * Whether a config built from these inputs would carry a native {@code responseJsonSchema}, the
     * effective model's capability aside.
     *
     * <p>Two conditions. Only a POJO {@link Class} has a native translation here, and only one
     * whose schema reaches no {@code JsonNode}: the native schema closes the object it describes
     * one as, so the model could return only {@code {}} for it. A {@code RowTypeInfo} wrapped in
     * {@code OutputSchema}, or any other form, has none. And the request must bind no tools:
     * outside a documented preview, Gemini answers a request combining function declarations with a
     * JSON response mime type with {@code 400 INVALID_ARGUMENT}, so a tool-carrying request keeps
     * its tools and drops the schema. This is the only connection whose answer the tools can move.
     *
     * @param outputSchema the schema the request would carry, or null for an unconstrained request
     * @param tools the tools the request would bind; null and empty alike mean none
     * @param arguments not read
     * @return true if {@code outputSchema} is a POJO {@link Class} that reaches no {@code JsonNode}
     *     and no tools would be bound
     */
    private boolean canApplyNativeStructuredOutput(
            Object outputSchema,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> arguments) {
        return outputSchema instanceof Class
                && (tools == null || tools.isEmpty())
                && canDescribeNatively((Class<?>) outputSchema);
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> arguments) {
        return chat(messages, tools, arguments, null);
    }

    /**
     * Translates {@code outputSchema} into Gemini's native {@code responseJsonSchema} when it is a
     * POJO {@link Class} and the request carries no tools, whatever the effective model. Any other
     * combination sends no derived schema.
     *
     * <p>The tools condition is a provider constraint rather than a preference: outside a
     * documented preview, Gemini answers a request that combines function declarations with a JSON
     * response mime type with {@code 400 INVALID_ARGUMENT}, "Function calling with a response mime
     * type: 'application/json' is unsupported". The request therefore proceeds with its tools and
     * without the schema.
     */
    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> arguments,
            Object outputSchema) {
        Map<String, Object> callerArgs = arguments != null ? arguments : Map.of();
        String modelName =
                StringValidationUtils.requireNonBlank(
                        callerArgs.get(MODEL.getKey()), MODEL.getKey());

        // Gemini requires the function name in tool results. Recover it from the matching
        // assistant tool call using the shared call ID.
        Map<String, String> toolCallIdToName = GeminiChatUtils.buildToolCallIdToNameMap(messages);

        try {
            List<Content> contents =
                    messages.stream()
                            .filter(m -> m.getRole() != MessageRole.SYSTEM)
                            .map(m -> GeminiChatUtils.convertToContent(m, toolCallIdToName))
                            .collect(Collectors.toList());

            GenerateContentConfig config = buildConfig(messages, tools, callerArgs, outputSchema);

            GenerateContentResponse response =
                    client.models.generateContent(modelName, contents, config);
            ChatMessage result = GeminiChatUtils.convertResponse(response);

            GenerateContentResponseUsageMetadata usage = response.usageMetadata().orElse(null);
            return new ChatResult(
                    result,
                    modelName,
                    null,
                    usage == null
                            ? null
                            : new TokenUsage(
                                    usage.promptTokenCount().map(Integer::longValue).orElse(null),
                                    usage.candidatesTokenCount()
                                            .map(Integer::longValue)
                                            .orElse(null)),
                    response.candidates()
                            .flatMap(c -> c.get(0).finishReason())
                            .map(Object::toString)
                            .orElse(null),
                    null);
        } catch (IllegalArgumentException e) {
            // Preserve the validation-error contract: surface IAE unwrapped, consistent with the
            // constructor.
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to call Gemini generateContent API.", e);
        }
    }

    // Per-call null clears the setup value. Direct connection calls have no setup defaults.
    private static <T> T requestOption(ResourceOption<T> option, Map<String, Object> arguments) {
        Object value = arguments.get(option.getKey());
        return value == null ? null : ResourceConfiguration.parse(option, value);
    }

    // Package-visible for unit testing of the request-config assembly.
    GenerateContentConfig buildConfig(
            List<ChatMessage> messages,
            List<org.apache.flink.agents.api.tools.Tool> tools,
            Map<String, Object> arguments,
            Object outputSchema) {
        if (arguments == null) {
            arguments = Map.of();
        }
        GenerateContentConfig.Builder builder = GenerateContentConfig.builder();

        Content systemInstruction = GeminiChatUtils.extractSystemInstruction(messages);
        if (systemInstruction != null) {
            builder.systemInstruction(systemInstruction);
        }

        Double temperature = requestOption(TEMPERATURE, arguments);
        if (temperature != null) {
            builder.temperature(temperature.floatValue());
        }

        Long maxOutputTokens = requestOption(MAX_OUTPUT_TOKENS, arguments);
        if (maxOutputTokens != null) {
            builder.maxOutputTokens(Math.toIntExact(maxOutputTokens));
        }

        Map<String, Object> additionalKwargs = requestOption(ADDITIONAL_KWARGS, arguments);
        if (additionalKwargs != null) {
            GeminiSetupConfiguration.validateAdditionalKwargs(additionalKwargs);
            applyAdditionalKwargs(builder, additionalKwargs);
        }

        if (tools != null && !tools.isEmpty()) {
            builder.tools(List.of(GeminiChatUtils.convertTools(tools)));
        }

        // Native structured output applies only for a POJO Class schema; any other schema form,
        // such as a RowTypeInfo wrapped in OutputSchema, keeps the prompt-engineering fallback.
        // Nothing above writes either field this branch sets: the keys read directly are
        // temperature and max_output_tokens, and applyAdditionalKwargs recognizes only top_k,
        // top_p and stop_sequences, so there is no caller-supplied value to collide with.
        //
        // The schema form and the empty-tools precondition are asked rather than restated, so the
        // branch applies whenever the query answers other than INFEASIBLE. Asked with the caller's
        // parameters rather than the consumed copy, so both ask about the same map. Model
        // capability is not asked: a caller that hands this connection a schema has already chosen
        // to send it.
        if (canApplyNativeStructuredOutput(outputSchema, tools, arguments)) {
            builder.responseMimeType("application/json");
            builder.responseJsonSchema(toNativeJsonSchema((Class<?>) outputSchema));
        }

        return builder.build();
    }

    // Derives the JSON Schema Gemini's responseJsonSchema field expects from a POJO class. Gemini
    // supports a subset of JSON Schema and ignores the keywords outside that subset server-side
    // without reporting which, so the shared schema and the options added to it are checked
    // against that published subset:
    //
    //   - The shared schema is DRAFT_2020_12, the draft whose keywords Gemini's supported list
    //     names: $defs and prefixItems are listed, while the older drafts' definitions and
    //     tuple-form items are not.
    //   - MAP_VALUES_AS_ADDITIONAL_PROPERTIES gives a Map its value schema, as an
    //     additionalProperties keyword carrying the declared value type. Without it, the map
    //     instead takes the additionalProperties:false of the option below and admits no entries
    //     at all.
    //   - FORBIDDEN_ADDITIONAL_PROPERTIES_BY_DEFAULT closes every object. No Gemini document states
    //     that a schema omitting the keyword is closed, and under ordinary JSON Schema semantics it
    //     is not, so without it a response may carry an undeclared key that the ObjectMapper
    //     read-back then rejects. If the service honors the keyword the object is closed; if it
    //     does not, the keyword is ignored like any other unsupported one, which is where omitting
    //     it would have left us. It applies to the enclosing object and leaves a Map's declared
    //     value schema alone.
    //   - Properties follow declaration order, which keeps the emitted document stable rather than
    //     alphabetized. It is not an ordering guarantee: Gemini's ordering knob is the non-standard
    //     propertyOrdering keyword, which the generator never emits.
    //
    // DEFINITION_FOR_MAIN_SCHEMA is deliberately absent. Without it a recursive type emits
    // {"$ref": "#"} at the recursion point, which is the form Google's own recursion example uses.
    // Enabling it instead produces a $defs entry referencing another $defs entry, a shape no
    // published Gemini example demonstrates.
    private static ObjectNode toNativeJsonSchema(Class<?> schemaClass) {
        ObjectNode schema = PojoJsonSchemaGenerator.generate(schemaClass, NATIVE_SCHEMA_OPTIONS);
        stripRefSiblings(schema);
        return schema;
    }

    // The options listed above toNativeJsonSchema. canDescribeNatively generates under the same
    // ones, because whether a type is reached depends on them: a Map's value type is reached only
    // under MAP_VALUES_AS_ADDITIONAL_PROPERTIES.
    private static final Option[] NATIVE_SCHEMA_OPTIONS = {
        Option.MAP_VALUES_AS_ADDITIONAL_PROPERTIES,
        Option.FORBIDDEN_ADDITIONAL_PROPERTIES_BY_DEFAULT
    };

    // A Jackson JsonNode holds any JSON value, but the generator describes it as an object, which
    // FORBIDDEN_ADDITIONAL_PROPERTIES_BY_DEFAULT then closes. The schema admits only {} for it, so
    // a model held to the schema returns that and the data is lost. A Map keeps its value schema
    // under MAP_VALUES_AS_ADDITIONAL_PROPERTIES, so it is not listed.
    private static final List<Class<?>> TYPES_WITHOUT_NATIVE_FORM = List.of(JsonNode.class);

    /**
     * Whether the native {@code responseJsonSchema} can state {@code schemaClass}'s contract, which
     * it cannot once the schema reaches a {@code JsonNode}.
     */
    private static boolean canDescribeNatively(Class<?> schemaClass) {
        return !PojoJsonSchemaGenerator.reachesAny(
                schemaClass, TYPES_WITHOUT_NATIVE_FORM, NATIVE_SCHEMA_OPTIONS);
    }

    // Gemini states that a sub-schema setting $ref may set no other property except those starting
    // with a $, so every non-$ sibling is removed wherever a $ref appears. The generator writes a
    // referencing field's own keywords beside the reference, and two shapes are measured to produce
    // the pairing: a described field whose type is used more than once, which is extracted into
    // $defs and referenced there, and a described field that recurses into its own type, which
    // references the document root. What the strip removes is not only documentation: a Map's value
    // schema is written beside a $ref the same way a description is.
    //
    // The test is on the $ref value rather than on the presence of a member named $ref, because a
    // POJO may declare a property called $ref: its schema is then an object sitting under the
    // enclosing properties map, which makes that map itself carry a $ref member while being an
    // ordinary properties map rather than a reference. A reference's own $ref value is a URI
    // string, so requiring a textual value tells the two apart. Matching on presence alone would
    // delete every other declared property from such a map while required still listed them,
    // producing a document nothing can satisfy.
    private static void stripRefSiblings(JsonNode node) {
        if (node instanceof ObjectNode && node.path("$ref").isTextual()) {
            ObjectNode object = (ObjectNode) node;
            List<String> siblings = new ArrayList<>();
            object.fieldNames()
                    .forEachRemaining(
                            name -> {
                                if (!name.startsWith("$")) {
                                    siblings.add(name);
                                }
                            });
            siblings.forEach(object::remove);
        }
        node.forEach(GeminiChatModelConnection::stripRefSiblings);
    }

    // Package-visible for unit testing of the additional-kwargs forwarding.
    void applyAdditionalKwargs(GenerateContentConfig.Builder builder, Map<String, Object> kwargs) {
        for (Map.Entry<String, Object> entry : kwargs.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            switch (key) {
                case "top_k":
                    // Gemini's protocol defines topK as a float, despite the OpenAI/Anthropic
                    // convention of an integer.
                    if (value instanceof Number) {
                        builder.topK(((Number) value).floatValue());
                    }
                    break;
                case "top_p":
                    if (value instanceof Number) {
                        builder.topP(((Number) value).floatValue());
                    }
                    break;
                case "stop_sequences":
                    if (value instanceof List) {
                        List<String> stopSequences =
                                ((List<?>) value)
                                        .stream()
                                                .filter(Objects::nonNull)
                                                .map(Object::toString)
                                                .collect(Collectors.toList());
                        builder.stopSequences(stopSequences);
                    }
                    break;
                default:
                    // The Gemini SDK's GenerateContentConfig.Builder is AutoValue-generated and
                    // does not accept arbitrary body fields (unlike Anthropic/OpenAI which expose
                    // putAdditionalBodyProperty). Surface a warning so the user can see which key
                    // was dropped instead of silently mis-configuring sampling.
                    LOG.warn(
                            "Ignoring additional_kwargs.{}: not recognized by the Gemini connector"
                                    + " (supported keys: top_k, top_p, stop_sequences).",
                            key);
                    break;
            }
        }
    }
}
