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

package org.apache.flink.agenticstreams.integrations.embeddingmodels.ollama;

import io.github.ollama4j.Ollama;
import io.github.ollama4j.exceptions.OllamaException;
import io.github.ollama4j.models.embed.OllamaEmbedRequest;
import io.github.ollama4j.models.embed.OllamaEmbedResult;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelConnection;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingModelUtils;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingResult;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingTokenUsage;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.integrations.embeddingmodels.ollama.OllamaEmbeddingConnectionConfiguration.HOST;

/**
 * An embedding model connection to an Ollama server.
 *
 * <p>Connection parameters are declared in {@link OllamaEmbeddingConnectionConfiguration}:
 *
 * <ul>
 *   <li><b>host</b> (required): URL of the Ollama server, such as {@code http://localhost:11434}.
 *       Passed to the ollama4j client without validation; an invalid URL fails, or may be
 *       normalized by the client, when the first request is made. Must not contain credentials or
 *       other sensitive information, because it may appear in logs and error messages.
 * </ul>
 *
 * <p>There is no {@code timeout} parameter: embedding requests have no client-side time limit,
 * because ollama4j does not bound them.
 *
 * <p>The connection does not pull models. Each model must already be available on the Ollama
 * server, for example through {@code ollama pull <model>}; otherwise the embedding request fails.
 *
 * <p>Unknown parameters are rejected.
 */
public class OllamaEmbeddingModelConnection extends BaseEmbeddingModelConnection {

    private static final String MODEL = OllamaEmbeddingSetupConfiguration.MODEL.getKey();
    private static final String TRUNCATE = OllamaEmbeddingSetupConfiguration.TRUNCATE.getKey();
    private static final String KEEP_ALIVE = OllamaEmbeddingSetupConfiguration.KEEP_ALIVE.getKey();

    private final Ollama ollamaAPI;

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
        this.ollamaAPI = new Ollama(config.get(HOST));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The parameters must include a non-blank string named {@code model}. Default models are
     * supplied by the setup. {@code truncate} must be a boolean. {@code keep_alive} must be an
     * Ollama duration string or a finite number of seconds, which is sent as a duration in seconds
     * such as {@code "300s"}. An omitted {@code truncate} sends true. Only a direct connection call
     * may pass a null {@code truncate} to use the server default. An omitted or null {@code
     * keep_alive} also uses the server default. Pass model options as flat parameters. The model
     * must already be available on the Ollama server; it is not pulled.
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

        OllamaEmbedResult response;
        try {
            response = ollamaAPI.embed(request);
        } catch (OllamaException e) {
            throw new RuntimeException("Error generating embeddings for texts", e);
        }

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
                    throw new IllegalArgumentException(TRUNCATE + ": expected a boolean");
                }
                request.setTruncate((Boolean) parameter);
            } else if (KEEP_ALIVE.equals(key)) {
                request.setKeepAlive(toDuration(parameter));
            } else {
                options.put(key, parameter);
            }
        }
        if (!options.isEmpty()) {
            request.setOptions(options);
        }
        return request;
    }

    private static String toDuration(Object keepAlive) {
        OllamaEmbeddingSetupConfiguration.validateKeepAlive(keepAlive);
        if (keepAlive instanceof Number) {
            return new BigDecimal(keepAlive.toString()).stripTrailingZeros().toPlainString() + "s";
        }
        return (String) keepAlive;
    }
}
