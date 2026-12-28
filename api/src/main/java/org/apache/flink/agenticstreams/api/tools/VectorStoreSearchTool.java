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

package org.apache.flink.agenticstreams.api.tools;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.Map;
import java.util.Objects;

/**
 * Search a vector store declared in the same agent.
 *
 * <p>The model passes only {@code query}. The tool returns a JSON list of {@code {"content": ...,
 * "metadata": ...}} entries, or {@code "No relevant documents found."}. Errors from the vector
 * store are thrown, not returned.
 *
 * <p>Register the tool under the same name as its {@code name}:
 *
 * <pre>{@code
 * agentsEnv.addResource(
 *         "search_flink_docs",
 *         ResourceType.TOOL,
 *         VectorStoreSearchTool.builder()
 *                 .name("search_flink_docs")
 *                 .description("Search the Flink documentation.")
 *                 .vectorStore("knowledge_base")
 *                 .maxResults(3)
 *                 .build());
 * }</pre>
 */
@Experimental(since = ApiVersions.V1_0_0)
public final class VectorStoreSearchTool {
    private VectorStoreSearchTool() {}

    /** Create a builder for a vector search tool descriptor. */
    public static Builder builder() {
        return new Builder();
    }

    /** Builder for {@link VectorStoreSearchTool}. */
    public static final class Builder {
        private String name;
        private String description;
        private String vectorStore;
        private int maxResults = 3;

        private Builder() {}

        /** Tool name shown to the model; must match the name the tool is registered under. */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /** Tool description shown to the model; it decides when the model searches. */
        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /** Name of the vector store resource to search. */
        public Builder vectorStore(String vectorStore) {
            this.vectorStore = vectorStore;
            return this;
        }

        /** Maximum number of documents returned per call. Defaults to 3; must be positive. */
        public Builder maxResults(int maxResults) {
            this.maxResults = maxResults;
            return this;
        }

        /** Build the descriptor for registration on an agent or execution environment. */
        public ResourceDescriptor build() {
            Objects.requireNonNull(name, "VectorStoreSearchTool requires name.");
            Objects.requireNonNull(description, "VectorStoreSearchTool requires description.");
            Objects.requireNonNull(vectorStore, "VectorStoreSearchTool requires vectorStore.");
            if (maxResults <= 0) {
                throw new IllegalArgumentException(
                        "VectorStoreSearchTool requires a positive maxResults, got "
                                + maxResults
                                + ".");
            }
            return new ResourceDescriptor(
                    ResourceName.Tool.VECTOR_STORE_SEARCH,
                    Map.of(
                            "name",
                            name,
                            "description",
                            description,
                            "vector_store",
                            vectorStore,
                            "max_results",
                            maxResults));
        }
    }
}
