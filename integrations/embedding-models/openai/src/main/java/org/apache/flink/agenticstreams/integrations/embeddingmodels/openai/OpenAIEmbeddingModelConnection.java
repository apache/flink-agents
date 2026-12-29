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
package org.apache.flink.agenticstreams.integrations.embeddingmodels.openai;

import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonField;
import com.openai.core.JsonString;
import com.openai.core.JsonValue;
import com.openai.core.RequestOptions;
import com.openai.core.Timeout;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import com.openai.models.embeddings.Embedding;
import com.openai.models.embeddings.EmbeddingCreateParams;
import com.openai.models.embeddings.EmbeddingValue;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelConnection;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingModelUtils;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingResult;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingTokenUsage;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.DIMENSIONS;
import static org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.ENCODING_FORMAT;
import static org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.EXTRA_HEADERS;
import static org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.EXTRA_QUERY;
import static org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.MODEL;
import static org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.TIMEOUT;

/**
 * Embedding model connection backed by the OpenAI Embeddings API or an OpenAI-compatible server.
 *
 * <p>Connection parameters are declared in {@link OpenAIEmbeddingConnectionConfiguration}:
 *
 * <ul>
 *   <li><b>api_key</b> (required): non-blank OpenAI API key; for an OpenAI-compatible server
 *       without authentication, pass a placeholder such as {@code "unused"}
 *   <li><b>base_url</b> (optional): non-blank base URL of the API (default: {@code
 *       https://api.openai.com/v1}). Passed to the OpenAI SDK without validation; an invalid URL
 *       fails when the connection is created or the first request is made. Must not contain
 *       credentials or other sensitive information, because it may appear in logs and error
 *       messages
 *   <li><b>timeout</b> (optional): timeout for each request attempt, applied to connecting,
 *       reading, writing, and the whole request; a {@link Duration}, a duration string such as
 *       {@code "30 s"}, or an integer number of milliseconds, from 0 to {@code Integer.MAX_VALUE}
 *       milliseconds and rounded up to whole milliseconds; 0 disables timeouts (default: 30 s)
 *   <li><b>max_retries</b> (optional): retries after a failed request attempt, at least 0 (default:
 *       3)
 *   <li><b>default_query</b> (optional): URL query parameters for every request. {@code
 *       extra_query} overrides matching keys.
 *   <li><b>default_headers</b> (optional): map of extra HTTP headers sent with every request, such
 *       as {@code OpenAI-Organization} and {@code OpenAI-Project}, or headers an OpenAI-compatible
 *       gateway needs. Names and values must be strings; HTTP rules for them are left to the SDK.
 *       Our validation errors never show header values; omitted sends no extra headers
 * </ul>
 *
 * <p>Unknown parameters are rejected, naming the parameter but not its value.
 */
public class OpenAIEmbeddingModelConnection extends BaseEmbeddingModelConnection {

    private static final Set<String> CONNECTION_KEYS =
            Set.of(
                    OpenAIEmbeddingConnectionConfiguration.API_KEY.getKey(),
                    OpenAIEmbeddingConnectionConfiguration.BASE_URL.getKey(),
                    OpenAIEmbeddingConnectionConfiguration.MAX_RETRIES.getKey(),
                    OpenAIEmbeddingConnectionConfiguration.DEFAULT_HEADERS.getKey(),
                    OpenAIEmbeddingConnectionConfiguration.DEFAULT_QUERY.getKey());

    private final OpenAIClient client;

    /**
     * Creates a connection from its declared initialization parameters.
     *
     * @throws IllegalArgumentException if a parameter is unknown, missing, or has an invalid value
     */
    public OpenAIEmbeddingModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                OpenAIEmbeddingConnectionConfiguration.fromArguments(
                        descriptor.getInitialArguments()));
    }

    private OpenAIEmbeddingModelConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            OpenAIEmbeddingConnectionConfiguration config) {
        super(descriptor, resourceContext);
        this.client = buildClient(config);
    }

    // visible for testing
    OpenAIEmbeddingModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext, OpenAIClient client) {
        super(descriptor, resourceContext);
        this.client = client;
    }

    private static OpenAIClient buildClient(OpenAIEmbeddingConnectionConfiguration config) {
        OpenAIOkHttpClient.Builder builder =
                new OpenAIOkHttpClient.Builder()
                        .apiKey(config.get(OpenAIEmbeddingConnectionConfiguration.API_KEY))
                        .baseUrl(config.get(OpenAIEmbeddingConnectionConfiguration.BASE_URL))
                        .timeout(
                                toSdkTimeout(
                                        config.get(OpenAIEmbeddingConnectionConfiguration.TIMEOUT)))
                        .maxRetries(config.get(OpenAIEmbeddingConnectionConfiguration.MAX_RETRIES));
        Map<String, String> headers =
                config.get(OpenAIEmbeddingConnectionConfiguration.DEFAULT_HEADERS);
        if (headers != null) {
            headers.forEach(builder::putHeader);
        }
        Map<String, String> query =
                config.get(OpenAIEmbeddingConnectionConfiguration.DEFAULT_QUERY);
        if (query != null) {
            query.forEach(builder::putQueryParam);
        }
        return builder.build();
    }

    /** Rounds a sub-millisecond remainder up, since the SDK applies whole milliseconds. */
    private static Timeout toSdkTimeout(Duration duration) {
        long millis = duration.toMillis();
        if (duration.getNano() % 1_000_000 != 0) {
            millis++;
        }
        Duration timeout = Duration.ofMillis(millis);
        return Timeout.builder()
                .connect(timeout)
                .read(timeout)
                .write(timeout)
                .request(timeout)
                .build();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The setup validates and resolves its parameters, including per-call overrides, before
     * calling this method. A direct caller supplies resolved parameters: {@code model}, {@code
     * encoding_format} ({@code "float"} when null or omitted; base64 responses are decoded), {@code
     * dimensions} (an integer; null or omitted sends none), HTTP options, and extra request body
     * properties such as {@code user}. Null extras are omitted. Value rules are left to the SDK and
     * OpenAI. An empty batch returns no embeddings without a request.
     *
     * @throws IllegalArgumentException if a parameter cannot be converted for the request, or an
     *     input override or connection option is supplied
     */
    @Override
    public EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
        List<String> texts =
                EmbeddingModelUtils.requireTextInputs(blocks, "OpenAIEmbeddingModelConnection");
        Map<String, Object> request = parameters == null ? Collections.emptyMap() : parameters;
        EmbeddingCreateParams params = buildParams(texts, request);
        if (texts.isEmpty()) {
            return new EmbeddingResult<>(new ArrayList<>(), null);
        }
        Duration timeout = ResourceConfiguration.parse(TIMEOUT, request.get(TIMEOUT.getKey()));
        RequestOptions options =
                timeout == null
                        ? RequestOptions.none()
                        : RequestOptions.builder().timeout(toSdkTimeout(timeout)).build();
        CreateEmbeddingResponse response = client.embeddings().create(params, options);

        // A compatible server may answer 200 without `data`; the count check below reports it
        // instead of the SDK's required-field exception.
        JsonField<List<Embedding>> dataField = response._data();
        List<Embedding> data;
        if (dataField.isMissing() || dataField.isNull()) {
            data = Collections.emptyList();
        } else {
            // Present but not a list of embeddings: report the payload, not a count of zero.
            data =
                    dataField
                            .asKnown()
                            .orElseThrow(
                                    () ->
                                            new RuntimeException(
                                                    "OpenAI returned a malformed data field: "
                                                            + dataField.asUnknown().orElse(null)));
        }
        if (data.size() != texts.size()) {
            throw new RuntimeException(
                    String.format(
                            "OpenAI returned %d embeddings for %d input texts.",
                            data.size(), texts.size()));
        }
        boolean base64 =
                params.encodingFormat()
                        .map(EmbeddingCreateParams.EncodingFormat.BASE64::equals)
                        .orElse(false);
        return new EmbeddingResult<>(orderEmbeddings(data, base64), extractTokenUsage(response));
    }

    /**
     * Places each vector at its response {@code index} so input order is preserved even if the API
     * reorders; an item without an index (some OpenAI-compatible servers omit it) keeps its
     * response position. Every slot must be filled exactly once, so a response whose indices are
     * out of range, duplicated, or contradict the positions of index-less items is rejected rather
     * than silently mapped.
     */
    private static List<float[]> orderEmbeddings(List<Embedding> data, boolean base64) {
        float[][] ordered = new float[data.size()][];
        for (int position = 0; position < data.size(); position++) {
            Embedding embedding = data.get(position);
            if (embedding == null) {
                throw new RuntimeException(
                        "OpenAI returned a malformed embedding at position " + position + ".");
            }
            JsonField<Long> index = embedding._index();
            long target;
            if (index.isMissing() || index.isNull()) {
                target = position;
            } else {
                // A present but non-integer index is a malformed response, not an absent one.
                Optional<Long> known = index.asKnown();
                if (known.isEmpty()) {
                    throw new RuntimeException(
                            String.format(
                                    "OpenAI returned a non-integer embedding index %s at position %d.",
                                    index.asUnknown().orElse(null), position));
                }
                target = known.get();
            }
            if (target < 0 || target >= data.size() || ordered[(int) target] != null) {
                throw new RuntimeException(
                        String.format(
                                "OpenAI returned an unexpected embedding index %d at position %d.",
                                target, position));
            }
            try {
                ordered[(int) target] = toVector(embedding, base64);
            } catch (RuntimeException e) {
                // A null, non-numeric or undecodable vector; name the position as Python does.
                throw new RuntimeException(
                        "OpenAI returned a malformed embedding at position " + position + ".", e);
            }
        }
        return new ArrayList<>(List.of(ordered));
    }

    /**
     * Decodes one response vector. Base64 payloads are decoded here rather than through the SDK,
     * which silently drops trailing bytes when the length is not a multiple of four; the wire
     * format is little-endian float32.
     */
    private static float[] toVector(Embedding embedding, boolean base64Requested) {
        EmbeddingValue value = embedding.embeddingValue();
        if (value.isBase64()) {
            if (!base64Requested) {
                // A string vector is only meaningful when base64 was asked for.
                throw new IllegalArgumentException(
                        "a string vector was returned although encoding_format was float.");
            }
            byte[] bytes = Base64.getDecoder().decode(value.asBase64());
            if (bytes.length % Float.BYTES != 0) {
                throw new IllegalArgumentException(
                        "base64 embedding has " + bytes.length + " bytes, not a multiple of 4.");
            }
            float[] vector = new float[bytes.length / Float.BYTES];
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector);
            return vector;
        }
        return EmbeddingModelUtils.toFloatArray(value.asFloats());
    }

    /** Converts an extra body value, naming only its key if the SDK cannot serialize it. */
    static JsonValue toJsonValue(String key, Object value) {
        try {
            return JsonValue.from(value);
        } catch (RuntimeException e) {
            // Do not chain the conversion failure: its message can contain the value.
            throw new IllegalArgumentException(
                    "OpenAI embedding value for key '" + key + "' cannot be sent as JSON");
        }
    }

    static void rejectConnectionOptions(Map<String, Object> parameters) {
        for (String key : CONNECTION_KEYS) {
            if (parameters.containsKey(key)) {
                throw new IllegalArgumentException(
                        key + ": set this option on the OpenAI embedding connection only");
            }
        }
    }

    static EmbeddingCreateParams buildParams(List<String> texts, Map<String, Object> parameters) {
        if (parameters.containsKey("input")) {
            throw new IllegalArgumentException("input is set by embed() and cannot be overridden");
        }
        rejectConnectionOptions(parameters);
        Map<String, Object> extras = new HashMap<>(parameters);
        EmbeddingCreateParams.Builder builder =
                EmbeddingCreateParams.builder().inputOfArrayOfStrings(texts);
        extras.remove(TIMEOUT.getKey());
        Map<String, String> headers =
                ResourceConfiguration.parse(EXTRA_HEADERS, extras.remove(EXTRA_HEADERS.getKey()));
        Map<String, String> query =
                ResourceConfiguration.parse(EXTRA_QUERY, extras.remove(EXTRA_QUERY.getKey()));
        if (headers != null) {
            headers.forEach(builder::putAdditionalHeader);
        }
        if (query != null) {
            query.forEach(builder::putAdditionalQueryParam);
        }
        Object model = extras.remove(MODEL.getKey());
        if (model != null) {
            builder.model(model.toString());
        }
        Object encodingFormat = extras.remove(ENCODING_FORMAT.getKey());
        builder.encodingFormat(
                EmbeddingCreateParams.EncodingFormat.of(
                        encodingFormat == null
                                ? ENCODING_FORMAT.getDefaultValue()
                                : encodingFormat.toString()));
        Object dimensions = extras.remove(DIMENSIONS.getKey());
        if (dimensions != null) {
            if (!(dimensions instanceof Integer
                    || dimensions instanceof Long
                    || dimensions instanceof Short
                    || dimensions instanceof Byte)) {
                throw new IllegalArgumentException(DIMENSIONS.getKey() + ": expected an integer");
            }
            builder.dimensions(((Number) dimensions).longValue());
        }
        for (Map.Entry<?, ?> entry : extras.entrySet()) {
            if (!(entry.getKey() instanceof String)) {
                throw new IllegalArgumentException("Embedding parameters: expected string keys");
            }
            if (entry.getValue() != null) {
                String key = (String) entry.getKey();
                builder.putAdditionalBodyProperty(key, toJsonValue(key, entry.getValue()));
            }
        }
        return builder.build();
    }

    /**
     * Tolerates servers that omit {@code usage} or some of its fields. Embedding requests have no
     * completion tokens, so a missing side of the usage equals the other side (as the DashScope
     * connection does) rather than being reported as zero.
     */
    private static EmbeddingTokenUsage extractTokenUsage(CreateEmbeddingResponse response) {
        Optional<CreateEmbeddingResponse.Usage> usage = response._usage().asKnown();
        if (usage.isEmpty()) {
            return null;
        }
        Optional<Long> prompt = usageCount(usage.get()._promptTokens());
        Optional<Long> total = usageCount(usage.get()._totalTokens());
        if (prompt.isEmpty() && total.isEmpty()) {
            return null;
        }
        long promptTokens = prompt.orElseGet(total::get);
        return new EmbeddingTokenUsage(promptTokens, total.orElse(promptTokens));
    }

    /**
     * A token count, also accepting the decimal-string form some compatible servers send (as the
     * Python connection does); anything else is treated as absent.
     */
    private static Optional<Long> usageCount(JsonField<Long> field) {
        Optional<Long> known = field.asKnown();
        if (known.isPresent()) {
            return known;
        }
        return field.asUnknown()
                .filter(value -> value instanceof JsonString)
                .map(value -> ((JsonString) value).value().trim())
                .filter(text -> !text.isEmpty() && text.chars().allMatch(Character::isDigit))
                .flatMap(
                        text -> {
                            try {
                                return Optional.of(Long.parseLong(text));
                            } catch (NumberFormatException e) {
                                return Optional.empty();
                            }
                        });
    }

    @Override
    public void close() {
        client.close();
    }
}
