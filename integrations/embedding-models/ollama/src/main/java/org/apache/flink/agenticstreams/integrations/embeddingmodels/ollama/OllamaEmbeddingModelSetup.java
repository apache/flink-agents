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

import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import static org.apache.flink.agenticstreams.integrations.embeddingmodels.ollama.OllamaEmbeddingSetupConfiguration.MODEL;

/**
 * An embedding model setup for Ollama.
 *
 * <p>Parameters are declared in {@link OllamaEmbeddingSetupConfiguration}:
 *
 * <ul>
 *   <li><b>connection</b> (required): name of the OllamaEmbeddingModelConnection resource
 *   <li><b>model</b> (optional): non-blank embedding model name (omitted or null at setup:
 *       nomic-embed-text)
 *   <li><b>truncate</b> (optional): whether Ollama truncates inputs that exceed the model's context
 *       length; if false, such inputs fail (default: true; null is not allowed)
 *   <li><b>keep_alive</b> (optional): how long the model stays loaded after a request, as an Ollama
 *       duration string such as {@code "5m"} or {@code "-1m"} or a finite number of seconds;
 *       omitted or null uses the Ollama server default
 *   <li><b>additional_kwargs</b> (optional): additional Ollama parameters sent with each request,
 *       such as {@code num_ctx}; entries named {@code model}, {@code truncate}, or {@code
 *       keep_alive} override the named parameters (default: empty)
 * </ul>
 *
 * <p>Unknown top-level setup parameters are rejected. Pass overrides directly to {@code embed}, for
 * example {@code Map.of("truncate", false, "num_ctx", 2048)}, not in {@code additional_kwargs}.
 * Only the supplied fields change for that call. A null {@code keep_alive} uses the server default;
 * {@code model} and {@code truncate} cannot be null on a call.
 */
public class OllamaEmbeddingModelSetup extends BaseEmbeddingModelSetup {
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
    }
}
