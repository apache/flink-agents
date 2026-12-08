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

import io.github.ollama4j.Ollama;
import io.github.ollama4j.exceptions.OllamaException;
import io.github.ollama4j.models.embed.OllamaEmbedRequest;
import io.github.ollama4j.models.embed.OllamaEmbedResult;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelConnection;
import org.apache.flink.agents.api.embedding.model.EmbeddingModelUtils;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.embedding.model.EmbeddingTokenUsage;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;

import java.util.*;

/** An embedding model integration for Ollama powered by the ollama4j client. */
public class OllamaEmbeddingModelConnection extends BaseEmbeddingModelConnection {

    private final Ollama ollamaAPI;

    public OllamaEmbeddingModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);
        String host =
                descriptor.getArgument("host") != null
                        ? descriptor.getArgument("host")
                        : "http://localhost:11434";
        this.ollamaAPI = new Ollama(host);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The parameters must include a non-blank string named {@code model}. Default models are
     * supplied by the setup.
     */
    @Override
    public EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
        List<String> texts =
                EmbeddingModelUtils.requireTextInputs(blocks, "OllamaEmbeddingModelConnection");
        Object value = parameters.get("model");
        if (!(value instanceof String) || ((String) value).isBlank()) {
            throw new IllegalArgumentException(
                    "Ollama embedding requires a non-blank 'model' argument.");
        }
        String model = (String) value;

        try {
            // Pull the model if needed
            ollamaAPI.pullModel(model);

            // Create embedding request with all input texts
            OllamaEmbedRequest requestModel = new OllamaEmbedRequest(model, texts);

            // Get embeddings from Ollama
            OllamaEmbedResult response = ollamaAPI.embed(requestModel);

            // Extract embeddings from the response
            List<List<Double>> embeddings = response.getEmbeddings();
            if (embeddings == null || embeddings.size() != texts.size()) {
                throw new RuntimeException("Mismatch between input texts and returned embeddings");
            }

            // Convert to float arrays
            List<float[]> results = new ArrayList<>();
            for (List<Double> embedding : embeddings) {
                float[] result = EmbeddingModelUtils.toFloatArray(embedding);
                results.add(result);
            }

            int tokens = response.getPromptEvalCount();
            return new EmbeddingResult<>(results, new EmbeddingTokenUsage(tokens, tokens));

        } catch (OllamaException e) {
            throw new RuntimeException("Error generating embeddings for texts", e);
        }
    }
}
