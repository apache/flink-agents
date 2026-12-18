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
package org.apache.flink.agents.integrations.embeddingmodels.openai;

import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;

import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.ADDITIONAL_KWARGS;
import static org.apache.flink.agents.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.MODEL;

/**
 * An embedding model setup for the OpenAI Embeddings API or an OpenAI-compatible server.
 *
 * <p>Parameters are declared in {@link OpenAIEmbeddingSetupConfiguration}, which inherits {@code
 * connection} from {@link
 * org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetupConfiguration}:
 *
 * <ul>
 *   <li><b>connection</b> (required): name of the OpenAIEmbeddingModelConnection resource
 *   <li><b>model</b> (required): non-blank embedding model name, such as {@code
 *       text-embedding-3-small}
 *   <li><b>encoding_format</b> (optional): {@code "float"} or {@code "base64"}; base64 responses
 *       are decoded (default: float)
 *   <li><b>dimensions</b> (optional): number of dimensions of the output embeddings, at least 1;
 *       only text-embedding-3 and later models support it; omitted uses the model default
 *   <li><b>additional_kwargs</b> (optional): map with string keys whose entries are sent as extra
 *       request body properties, such as {@code user}, entries with a null value omitted; entries
 *       named {@code model}, {@code encoding_format}, or {@code dimensions} override the named
 *       parameters, and {@code input} is rejected (default: empty)
 * </ul>
 *
 * <p>Unknown parameters are rejected, naming the parameter but not its value. Per-call parameters
 * override these key by key and are validated by the same rules before any request, so a per-call
 * {@code additional_kwargs} map replaces the setup's map, except that entries which set a named
 * parameter stay in effect until that parameter is overridden.
 */
public class OpenAIEmbeddingModelSetup extends BaseEmbeddingModelSetup {
    private final OpenAIEmbeddingSetupConfiguration configuration;

    /**
     * Creates a setup from its declared initialization parameters.
     *
     * @throws IllegalArgumentException if a parameter is unknown, missing, or has an invalid value,
     *     including an {@code additional_kwargs} value that cannot be sent as JSON
     */
    public OpenAIEmbeddingModelSetup(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                OpenAIEmbeddingSetupConfiguration.fromArguments(descriptor.getInitialArguments()),
                resourceContext);
    }

    private OpenAIEmbeddingModelSetup(
            OpenAIEmbeddingSetupConfiguration configuration, ResourceContext resourceContext) {
        super(configuration, resourceContext);
        this.model = configuration.get(MODEL);
        this.configuration = configuration;
        // Values are sent as JSON on every request; convert them here so a value the SDK cannot
        // serialize fails at construction rather than on the first embed call.
        for (Map.Entry<String, Object> entry : configuration.get(ADDITIONAL_KWARGS).entrySet()) {
            if (entry.getValue() != null) {
                OpenAIEmbeddingModelConnection.toJsonValue(entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * Returns the OpenAI request parameters of this setup: {@code model} and {@code
     * encoding_format}, {@code dimensions} when set, and {@code additional_kwargs} when it is not
     * empty.
     */
    @Override
    public Map<String, Object> getParameters() {
        return configuration.modelParameters();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Per-call parameters are validated by the rules of this setup's parameters before any
     * request, also for an empty batch; values are converted as at creation.
     *
     * @throws IllegalArgumentException if a per-call parameter is unknown or has an invalid value
     */
    @Override
    public EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
        return super.embed(blocks, OpenAIEmbeddingSetupConfiguration.checkOverrides(parameters));
    }
}
