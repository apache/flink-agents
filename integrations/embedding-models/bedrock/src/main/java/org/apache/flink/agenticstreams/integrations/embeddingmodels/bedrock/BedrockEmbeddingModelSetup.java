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

package org.apache.flink.agenticstreams.integrations.embeddingmodels.bedrock;

import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import static org.apache.flink.agenticstreams.integrations.embeddingmodels.bedrock.BedrockEmbeddingSetupConfiguration.MODEL;

/**
 * Embedding model setup for Bedrock Titan Text Embeddings.
 *
 * <p>Parameters are declared in {@link BedrockEmbeddingSetupConfiguration}, which inherits {@code
 * connection} and {@code additional_kwargs} from {@link
 * org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetupConfiguration}:
 *
 * <ul>
 *   <li><b>connection</b> (required): name of the BedrockEmbeddingModelConnection resource
 *   <li><b>model</b> (optional): model ID (default: amazon.titan-embed-text-v2:0). Requests use the
 *       Titan Text Embeddings V2 format.
 *   <li><b>dimensions</b> (optional): embedding dimensions (256, 512, or 1024)
 *   <li><b>additional_kwargs</b> (optional): overrides of model and dimensions at initialization
 * </ul>
 *
 * <p>Supply overrides directly to {@code embed}, not inside {@code additional_kwargs}. Unsupported
 * parameters are rejected both at initialization and before each request.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @EmbeddingModelSetup
 * public static ResourceDescriptor bedrockEmbeddingSetup() {
 *     return ResourceDescriptor.Builder.newBuilder(BedrockEmbeddingModelSetup.class.getName())
 *             .addInitialArgument("connection", "bedrockEmbedding")
 *             .addInitialArgument("model", "amazon.titan-embed-text-v2:0")
 *             .addInitialArgument("dimensions", 1024)
 *             .build();
 * }
 * }</pre>
 */
public class BedrockEmbeddingModelSetup extends BaseEmbeddingModelSetup {
    /**
     * Creates a setup from its declared initialization parameters.
     *
     * @throws IllegalArgumentException if a parameter is unknown, missing, or has an invalid value
     */
    public BedrockEmbeddingModelSetup(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                BedrockEmbeddingSetupConfiguration.fromArguments(descriptor.getInitialArguments()),
                resourceContext);
    }

    private BedrockEmbeddingModelSetup(
            BedrockEmbeddingSetupConfiguration config, ResourceContext resourceContext) {
        super(config, resourceContext);
        this.model = config.get(MODEL);
    }
}
