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

import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import java.util.Map;

import static org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.ADDITIONAL_KWARGS;
import static org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingSetupConfiguration.MODEL;

/**
 * An embedding model setup for the OpenAI Embeddings API or an OpenAI-compatible server.
 *
 * <p>Parameters are declared in {@link OpenAIEmbeddingSetupConfiguration}:
 *
 * <ul>
 *   <li><b>connection</b> (required): name of the OpenAIEmbeddingModelConnection resource
 *   <li><b>model</b> (required): non-blank embedding model name, such as {@code
 *       text-embedding-3-small}
 *   <li><b>encoding_format</b> (optional): {@code "float"} or {@code "base64"}; base64 responses
 *       are decoded (default: float)
 *   <li><b>dimensions</b> (optional): number of dimensions of the output embeddings, at least 1;
 *       only text-embedding-3 and later models support it; omitted uses the model default
 *   <li><b>extra_headers</b> (optional): request headers that override matching connection defaults
 *   <li><b>extra_query</b> (optional): additional URL query parameters
 *   <li><b>timeout</b> (optional): override the connection timeout, or use zero to disable timeouts
 *   <li><b>additional_kwargs</b> (optional): overrides for named parameters and extra request body
 *       fields such as {@code user}. Null extra fields are omitted.
 * </ul>
 *
 * <p>Unknown top-level setup parameters are rejected. Pass flat overrides to {@code embed}, for
 * example {@code Map.of("user", "batch")}. Each override replaces just that field for one call. A
 * null {@code dimensions} or extra omits it from the request. {@code additional_kwargs} is allowed
 * only at initialization. The input always comes from {@code embed}.
 */
public class OpenAIEmbeddingModelSetup extends BaseEmbeddingModelSetup {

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
        // Values are sent as JSON on every request; convert them here so a value the SDK cannot
        // serialize fails at construction rather than on the first embed call.
        for (Map.Entry<String, Object> entry : configuration.get(ADDITIONAL_KWARGS).entrySet()) {
            if (entry.getValue() != null) {
                OpenAIEmbeddingModelConnection.toJsonValue(entry.getKey(), entry.getValue());
            }
        }
    }
}
