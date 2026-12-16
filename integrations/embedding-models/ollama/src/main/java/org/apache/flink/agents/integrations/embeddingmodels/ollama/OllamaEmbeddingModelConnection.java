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

package org.apache.flink.agents.integrations.embeddingmodels.ollama;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import io.github.ollama4j.Ollama;
import io.github.ollama4j.exceptions.OllamaException;
import io.github.ollama4j.models.embed.OllamaEmbedRequest;
import io.github.ollama4j.models.embed.OllamaEmbedResult;
import io.github.ollama4j.utils.Utils;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelConnection;
import org.apache.flink.agents.api.embedding.model.EmbeddingModelUtils;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.embedding.model.EmbeddingTokenUsage;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.annotation.VisibleForTesting;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.integrations.embeddingmodels.ollama.OllamaEmbeddingConnectionConfiguration.HOST;
import static org.apache.flink.agents.integrations.embeddingmodels.ollama.OllamaEmbeddingConnectionConfiguration.TIMEOUT;

/**
 * An embedding model connection to an Ollama server.
 *
 * <p>Connection parameters are declared in {@link OllamaEmbeddingConnectionConfiguration}:
 *
 * <ul>
 *   <li><b>host</b> (required): URL of the Ollama server, for example {@code
 *       http://localhost:11434}. It needs a lowercase {@code http://} or {@code https://} scheme; a
 *       host name, optionally ending in a dot, of dot-separated labels of letters, digits and inner
 *       hyphens (no underscores; not only digits and dots; not a {@code 0x} hexadecimal number;
 *       with several labels the last one starts with a letter), an IPv4 address, or a bracketed
 *       IPv6 address without a zone id; an optional port from 1 to 65535; and an optional path,
 *       which may end with one {@code /}, without empty, {@code .} or {@code ..} segments. It must
 *       be ASCII and may not contain whitespace, {@code @}, a query or a fragment; path characters
 *       must be URL path characters or {@code %XX} escapes.
 *   <li><b>timeout</b> (optional): timeout in whole seconds for each request to the Ollama server,
 *       including pulling the model; greater than 0 and at most 86400, default 60
 * </ul>
 *
 * <p>Unknown parameters are rejected.
 */
public class OllamaEmbeddingModelConnection extends BaseEmbeddingModelConnection {

    private static final String MODEL = OllamaEmbeddingSetupConfiguration.MODEL.getKey();
    private static final String TRUNCATE = OllamaEmbeddingSetupConfiguration.TRUNCATE.getKey();
    private static final String KEEP_ALIVE = OllamaEmbeddingSetupConfiguration.KEEP_ALIVE.getKey();

    private static final ObjectWriter REQUEST_WRITER =
            Utils.getObjectMapper()
                    .copy()
                    .setSerializationInclusion(JsonInclude.Include.NON_NULL)
                    .writerFor(OllamaEmbedRequest.class);

    private static final ObjectReader RESULT_READER =
            Utils.getObjectMapper()
                    .readerFor(OllamaEmbedResult.class)
                    .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final Ollama ollamaAPI;
    private final HttpClient httpClient;
    private final URI embedUri;
    private final Duration requestTimeout;

    /**
     * Creates a connection from its declared initialization parameters.
     *
     * @throws IllegalArgumentException if a parameter is unknown, missing, or has an invalid value
     */
    public OllamaEmbeddingModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                OllamaEmbeddingConnectionConfiguration.fromArguments(
                        descriptor.getInitialArguments()));
    }

    private OllamaEmbeddingModelConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            OllamaEmbeddingConnectionConfiguration config) {
        super(descriptor, resourceContext);
        String host = config.get(HOST);
        String baseUrl = host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
        this.embedUri = URI.create(baseUrl + "/api/embed");
        this.requestTimeout = Duration.ofSeconds(config.get(TIMEOUT));
        this.ollamaAPI = new Ollama(host);
        this.ollamaAPI.setRequestTimeoutSeconds(config.get(TIMEOUT));
        this.httpClient = HttpClient.newBuilder().connectTimeout(requestTimeout).build();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The parameters must include a non-blank string named {@code model}. Default models are
     * supplied by the setup. {@code truncate} must be a boolean. {@code keep_alive} must be a
     * non-blank Ollama duration string or a finite number of seconds, which is sent as a duration
     * in seconds such as {@code "300s"}. An omitted {@code truncate} sends true; an explicit null
     * {@code truncate} and an omitted or null {@code keep_alive} use the server default. Every
     * other parameter is sent as an Ollama model option.
     */
    @Override
    public EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
        List<String> texts =
                EmbeddingModelUtils.requireTextInputs(blocks, "OllamaEmbeddingModelConnection");
        Object value = parameters.get(MODEL);
        if (!(value instanceof String) || ((String) value).isBlank()) {
            throw new IllegalArgumentException(
                    "Ollama embedding requires a non-blank 'model' argument.");
        }
        String model = (String) value;
        OllamaEmbedRequest request = buildRequest(model, texts, parameters);
        // Serialize before pulling so an unserializable option fails without a download.
        String body;
        try {
            body = REQUEST_WRITER.writeValueAsString(request);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Error generating embeddings for texts", e);
        }

        try {
            // Pull the model if needed
            ollamaAPI.pullModel(model);
        } catch (OllamaException e) {
            throw new RuntimeException("Error generating embeddings for texts", e);
        }

        OllamaEmbedResult response = send(body);

        // Extract embeddings from the response
        List<List<Double>> embeddings = response.getEmbeddings();
        if (embeddings == null || embeddings.size() != texts.size()) {
            throw new RuntimeException("Mismatch between input texts and returned embeddings");
        }

        // Convert to float arrays
        List<float[]> results = new ArrayList<>();
        for (List<Double> embedding : embeddings) {
            results.add(EmbeddingModelUtils.toFloatArray(embedding));
        }

        int tokens = response.getPromptEvalCount();
        return new EmbeddingResult<>(results, new EmbeddingTokenUsage(tokens, tokens));
    }

    private static OllamaEmbedRequest buildRequest(
            String model, List<String> texts, Map<String, Object> parameters) {
        OllamaEmbedRequest request = new OllamaEmbedRequest(model, texts);
        // Truncate by default, matching the setup default. Only an explicit per-call null
        // omits the field and leaves the choice to the server.
        request.setTruncate(true);
        Map<String, Object> options = new HashMap<>();
        for (Map.Entry<String, Object> entry : parameters.entrySet()) {
            String key = entry.getKey();
            Object parameter = entry.getValue();
            if (MODEL.equals(key)) {
                continue;
            }
            if (TRUNCATE.equals(key)) {
                if (parameter != null && !(parameter instanceof Boolean)) {
                    throw new IllegalArgumentException(
                            TRUNCATE + ": expected a boolean, got '" + parameter + "'");
                }
                request.setTruncate((Boolean) parameter);
            } else if (KEEP_ALIVE.equals(key)) {
                request.setKeepAlive(OllamaEmbeddingSetupConfiguration.toDuration(parameter));
            } else {
                options.put(key, parameter);
            }
        }
        if (!options.isEmpty()) {
            request.setOptions(options);
        }
        return request;
    }

    @VisibleForTesting
    HttpRequest newEmbedHttpRequest(String body) {
        return HttpRequest.newBuilder(embedUri)
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    @VisibleForTesting
    HttpClient httpClient() {
        return httpClient;
    }

    @VisibleForTesting
    Ollama ollamaClient() {
        return ollamaAPI;
    }

    private OllamaEmbedResult send(String body) {
        try {
            HttpRequest httpRequest = newEmbedHttpRequest(body);
            HttpResponse<String> response =
                    httpClient.send(
                            httpRequest,
                            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new RuntimeException(
                        "Ollama embedding request to "
                                + embedUri
                                + " failed with HTTP status "
                                + response.statusCode()
                                + ": "
                                + response.body());
            }
            return RESULT_READER.readValue(response.body());
        } catch (IOException e) {
            throw new RuntimeException("Error generating embeddings for texts", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Error generating embeddings for texts", e);
        }
    }
}
