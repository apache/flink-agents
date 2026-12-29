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

package org.apache.flink.agenticstreams.api.rerank;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.utils.StringValidationUtils;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A synchronous rerank model bound to a named {@link BaseRerankModelConnection}. Opening a setup
 * resolves the shared connection. Closing the setup releases only its reference.
 */
@Experimental(since = ApiVersions.V1_0_0)
public abstract class BaseRerankModelSetup extends Resource {
    private final String connectionName;
    private final String model;
    @Nullable private BaseRerankModelConnection connection;

    /**
     * Construct a rerank model setup from a resource descriptor.
     *
     * <p>Requires non-blank {@code connection} and {@code model} arguments.
     */
    protected BaseRerankModelSetup(
            ResourceDescriptor descriptor, @Nullable ResourceContext resourceContext) {
        super(Objects.requireNonNull(descriptor, "descriptor"), resourceContext);
        this.connectionName =
                StringValidationUtils.requireNonBlank(
                        descriptor.getArgument("connection"), "connection");
        this.model =
                StringValidationUtils.requireNonBlank(descriptor.getArgument("model"), "model");
    }

    public String getConnectionName() {
        return connectionName;
    }

    public String getModel() {
        return model;
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.RERANK_MODEL;
    }

    @Override
    public void open() throws Exception {
        super.open();
        if (connection != null) {
            return;
        }
        if (resourceContext == null) {
            throw new IllegalStateException(
                    "ResourceContext is required to resolve rerank model connection '"
                            + connectionName
                            + "'.");
        }
        Resource resource =
                resourceContext.getResource(connectionName, ResourceType.RERANK_MODEL_CONNECTION);
        if (!(resource instanceof BaseRerankModelConnection)) {
            throw new IllegalArgumentException(
                    "Resource '"
                            + connectionName
                            + "' of type RERANK_MODEL_CONNECTION is not a"
                            + " BaseRerankModelConnection: "
                            + (resource == null ? "null" : resource.getClass().getName()));
        }
        connection = (BaseRerankModelConnection) resource;
    }

    @Override
    public void close() throws Exception {
        connection = null;
        super.close();
    }

    /**
     * Return the shared connection resolved by {@link #open()}.
     *
     * @throws IllegalStateException if the setup has not been opened or has been closed
     */
    protected BaseRerankModelConnection getConnection() {
        if (connection == null) {
            throw new IllegalStateException(
                    "Rerank model setup is not open. Call open() before using it.");
        }
        return connection;
    }

    /** Return the provider's default request parameters for this setup. */
    protected Map<String, Object> getModelParameters() {
        return Map.of();
    }

    /** Rank documents using the configured model parameters and request timeout. */
    public RerankResult rerank(DataContentBlock query, List<? extends DataContentBlock> documents) {
        return rerank(query, documents, Map.of());
    }

    /** Rank documents with per-call model parameters and the configured request timeout. */
    public RerankResult rerank(
            DataContentBlock query,
            List<? extends DataContentBlock> documents,
            @Nullable Map<String, Object> modelParameters) {
        return rerank(query, documents, modelParameters, null);
    }

    /**
     * Rank documents against the query.
     *
     * <p>Call model parameters override matching resource configuration. If an option is absent
     * from both, the provider default applies.
     *
     * @param query query to rank the documents against
     * @param documents candidates in request order, which determines the index in each hit
     * @param modelParameters model parameters for this call, such as {@code top_n}, {@code
     *     return_documents}, and {@code instruct}. Must not contain {@code model}.
     * @param timeout HTTP timeout for this request, or null to use the configured request timeout
     */
    public RerankResult rerank(
            DataContentBlock query,
            List<? extends DataContentBlock> documents,
            @Nullable Map<String, Object> modelParameters,
            @Nullable Duration timeout) {
        Map<String, Object> parameters = new HashMap<>(getModelParameters());
        if (modelParameters != null) {
            if (modelParameters.containsKey("model")) {
                throw new IllegalArgumentException(
                        "modelParameters cannot override the setup's model.");
            }
            parameters.putAll(modelParameters);
        }
        parameters.remove("model");
        return getConnection().rerank(model, query, documents, parameters, timeout);
    }
}
