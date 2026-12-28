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
 * Unless required by applicable law or agreed in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.flink.agenticstreams.api.embedding.model;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import java.util.List;
import java.util.Map;

/**
 * Abstraction of embedding model connection.
 *
 * <p>Responsible for managing embedding model service connection configurations, such as Service
 * address, API key, connection timeout, and authentication information. Model selection and
 * defaults belong to the setup.
 *
 * <p>Provider-specific parameters are passed to the embedding service through the {@code
 * parameters} argument of {@code embed}. Supported parameters are documented by each concrete
 * connection.
 */
@Stable(since = ApiVersions.V1_0_0)
public abstract class BaseEmbeddingModelConnection extends Resource {

    public BaseEmbeddingModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.EMBEDDING_MODEL_CONNECTION;
    }

    /**
     * Generate one vector for text, with optional provider token usage.
     *
     * @param parameters provider-specific parameters passed to the embedding service
     */
    public EmbeddingResult<float[]> embed(String text, Map<String, Object> parameters) {
        return embed(new TextBlock(text), parameters);
    }

    /**
     * Generate one vector for a supported block by invoking the batch implementation.
     *
     * @param parameters provider-specific parameters passed to the embedding service
     */
    public EmbeddingResult<float[]> embed(DataContentBlock block, Map<String, Object> parameters) {
        return EmbeddingModelUtils.singleResult(embed(List.of(block), parameters));
    }

    /**
     * Generate one vector per block in input order, with optional usage for the batch.
     *
     * <p>Providers must reject unsupported content before making service calls. Text-only providers
     * can use {@link EmbeddingModelUtils#requireTextInputs(List, String)}.
     *
     * @param parameters provider-specific parameters passed to the embedding service
     */
    public abstract EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters);
}
