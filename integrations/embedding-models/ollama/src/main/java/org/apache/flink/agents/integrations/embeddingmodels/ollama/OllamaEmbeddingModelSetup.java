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

import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;

import java.util.Map;

import static org.apache.flink.agents.integrations.embeddingmodels.ollama.OllamaEmbeddingSetupConfiguration.MODEL;

/**
 * An embedding model setup for Ollama.
 *
 * <p>Parameters are declared in {@link OllamaEmbeddingSetupConfiguration}, which inherits {@code
 * connection} from {@link
 * org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetupConfiguration}:
 *
 * <ul>
 *   <li><b>connection</b> (required): name of the OllamaEmbeddingModelConnection resource
 *   <li><b>model</b> (optional): embedding model name (default: nomic-embed-text)
 *   <li><b>truncate</b> (optional): whether Ollama truncates inputs that exceed the model's context
 *       length; if false, such inputs fail (default: true)
 *   <li><b>keep_alive</b> (optional): how long the model stays loaded after a request, as an Ollama
 *       duration string such as {@code "5m"} or {@code "-1m"} or a number of seconds with an
 *       absolute value of at most 9223372036; blank strings are rejected and omitted or null uses
 *       the Ollama server default
 *   <li><b>additional_kwargs</b> (optional): additional Ollama parameters sent with each request,
 *       such as {@code num_ctx}; entries named {@code model}, {@code truncate}, or {@code
 *       keep_alive} override the named parameters (default: empty)
 * </ul>
 *
 * <p>Unknown parameters are rejected.
 */
public class OllamaEmbeddingModelSetup extends BaseEmbeddingModelSetup {
    private final OllamaEmbeddingSetupConfiguration configuration;

    /**
     * Creates a setup from its declared initialization parameters.
     *
     * @throws IllegalArgumentException if a parameter is unknown, missing, or has an invalid value
     */
    public OllamaEmbeddingModelSetup(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                OllamaEmbeddingSetupConfiguration.fromArguments(descriptor.getInitialArguments()),
                resourceContext);
    }

    private OllamaEmbeddingModelSetup(
            OllamaEmbeddingSetupConfiguration configuration, ResourceContext resourceContext) {
        super(configuration, resourceContext);
        this.model = configuration.get(MODEL);
        this.configuration = configuration;
    }

    /**
     * Returns the Ollama request parameters of this setup: the {@code additional_kwargs} entries
     * with {@code model}, {@code truncate}, and {@code keep_alive} when it is set.
     */
    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> parameters = configuration.modelParameters();
        parameters.put(MODEL.getKey(), model);
        return parameters;
    }
}
