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

package org.apache.flink.agenticstreams.api.embedding.model;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.util.Preconditions;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Base class for embedding model setup configurations.
 *
 * <p>This class provides common setup functionality for embedding models, including connection
 * management and model configuration.
 *
 * <p>Each setup must have a model. Concrete implementations may use a default when the user does
 * not specify one.
 */
@Stable(since = ApiVersions.V1_0_0)
public abstract class BaseEmbeddingModelSetup extends Resource {
    protected String model;

    private final BaseEmbeddingModelSetupConfiguration setupConfiguration;
    private final String connectionName;
    @Nullable private BaseEmbeddingModelConnection connection;

    // TODO: Remove this entry point after provider and cross-language subclasses migrate to
    // parsed configurations.
    public BaseEmbeddingModelSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                BaseEmbeddingModelSetupConfiguration.extractCommonConfiguration(
                        descriptor.getInitialArguments()),
                resourceContext);
        Object value = descriptor.getInitialArguments().get("model");
        if (value != null && !(value instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        this.model = (String) value;
        if (model != null && model.isBlank()) {
            throw new IllegalArgumentException("Embedding model setup model must not be blank.");
        }
    }

    /**
     * Initialize common setup state from an already parsed provider configuration. The provider
     * sets {@link #model} from its own model declaration.
     */
    protected BaseEmbeddingModelSetup(
            BaseEmbeddingModelSetupConfiguration configuration, ResourceContext resourceContext) {
        this.resourceContext = resourceContext;
        this.setupConfiguration = configuration;
        this.connectionName = configuration.get(BaseEmbeddingModelSetupConfiguration.CONNECTION);
    }

    /**
     * Trigger construction for resource objects.
     *
     * <p>Currently, in cross-language invocation scenarios, constructing resource object within an
     * async thread may encounter issues. We resolved this issue by moving the construction of the
     * resources object out of the method to be async executed and invoking it in the main thread.
     */
    @Override
    public void open() throws Exception {
        this.connection =
                (BaseEmbeddingModelConnection)
                        resourceContext.getResource(
                                connectionName, ResourceType.EMBEDDING_MODEL_CONNECTION);
    }

    /** Returns a fresh, flat map of the setup's declared request options and provider extras. */
    public Map<String, Object> getParameters() {
        return setupConfiguration.requestParameters();
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.EMBEDDING_MODEL;
    }

    private BaseEmbeddingModelConnection getConnection() {
        return Preconditions.checkNotNull(
                connection,
                "Connection is not initialized. Ensure open() is called before embed().");
    }

    /**
     * Get the model name.
     *
     * @return The model name
     */
    public String getModel() {
        return model;
    }

    /** Generate one vector for text, with optional provider token usage. */
    public EmbeddingResult<float[]> embed(String text) {
        return embed(text, Collections.emptyMap());
    }

    /**
     * Generate one vector for text, with optional provider token usage.
     *
     * @param parameters optional overrides of this setup's settings for this call, such as {@code
     *     model}
     */
    public EmbeddingResult<float[]> embed(String text, Map<String, Object> parameters) {
        return embed(new TextBlock(text), parameters);
    }

    /** Generate one vector for a supported data content block. */
    public EmbeddingResult<float[]> embed(DataContentBlock block) {
        return embed(block, Collections.emptyMap());
    }

    /**
     * Generate one vector for a supported data content block.
     *
     * @param parameters optional overrides of this setup's settings for this call, such as {@code
     *     model}
     */
    public EmbeddingResult<float[]> embed(DataContentBlock block, Map<String, Object> parameters) {
        return EmbeddingModelUtils.singleResult(embed(List.of(block), parameters));
    }

    /** Generate one vector per block in input order, with optional usage for the batch. */
    public EmbeddingResult<List<float[]>> embed(List<? extends DataContentBlock> blocks) {
        return embed(blocks, Collections.emptyMap());
    }

    /**
     * Generate one vector per block in input order, with optional usage for the batch.
     *
     * <p>Pass overrides as a flat map. A supplied value replaces the setup value for this call
     * only, including an explicit null for a nullable option. Setups that support {@code
     * additional_kwargs} accept it only at initialization.
     *
     * @param parameters optional overrides of this setup's settings for this call, such as {@code
     *     model}
     */
    public EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
        Map<String, Object> merged = new HashMap<>(getParameters());
        if (parameters != null && !parameters.isEmpty()) {
            merged.putAll(setupConfiguration.parseParameters(parameters));
        }
        return getConnection().embed(blocks, merged);
    }
}
