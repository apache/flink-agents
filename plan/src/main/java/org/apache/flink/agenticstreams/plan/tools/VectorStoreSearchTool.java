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

package org.apache.flink.agenticstreams.plan.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;

import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Search a vector store resolved once in the current agent scope. */
public final class VectorStoreSearchTool extends Tool {
    /** Initialization parameters shared by Java and Python tool descriptors. */
    @Experimental(since = ApiVersions.V1_0_0)
    public static final class Configuration extends ResourceConfiguration {
        public static final String RESOURCE_NAME = ResourceName.Tool.VECTOR_STORE_SEARCH;
        public static final ResourceOption<String> NAME =
                ResourceOption.builder("name", String.class)
                        .required()
                        .description("Tool name shown to the model.")
                        .build();
        public static final ResourceOption<String> DESCRIPTION =
                ResourceOption.builder("description", String.class)
                        .required()
                        .description("Tool description shown to the model.")
                        .build();
        public static final ResourceOption<String> VECTOR_STORE =
                ResourceOption.builder("vector_store", String.class)
                        .required()
                        .description("Name of the vector store resource.")
                        .build();
        public static final ResourceOption<Integer> MAX_RESULTS =
                ResourceOption.builder("max_results", Integer.class)
                        .defaultValue(3)
                        .constraint(NumericRange.greaterThan(0))
                        .description("Maximum number of documents per search.")
                        .build();

        private Configuration(Map<String, Object> arguments) {
            super(arguments);
        }
    }

    static final String NO_RESULTS_MESSAGE = "No relevant documents found.";
    static final String QUERY_PARAMETER = "query";

    private static final String INPUT_SCHEMA =
            "{\"type\":\"object\","
                    + "\"properties\":{"
                    + "\"query\":{\"type\":\"string\",\"description\":"
                    + "\"Natural-language query describing the information to find.\"}"
                    + "},"
                    + "\"required\":[\"query\"]}";

    /**
     * Writes search results. Besides Jackson's defaults (NaN and infinities as strings, byte arrays
     * as Base64), it writes {@code java.time} values and {@code Date} as ISO-8601 strings and
     * property-less objects as {@code {}}, so that one unusual metadata value cannot fail the whole
     * response.
     */
    private static final ObjectMapper MAPPER =
            new ObjectMapper()
                    .registerModule(
                            new SimpleModule()
                                    .addSerializer(
                                            TemporalAccessor.class, ToStringSerializer.instance))
                    .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final String vectorStore;
    private final int maxResults;

    /** Resolved in {@link #open()}; calls may run concurrently in async workers. */
    private transient volatile BaseVectorStore resolvedStore;

    public VectorStoreSearchTool(ResourceDescriptor descriptor, ResourceContext context) {
        this(new Configuration(descriptor.getInitialArguments()), context);
    }

    private VectorStoreSearchTool(Configuration config, ResourceContext context) {
        super(
                new ToolMetadata(
                        config.get(Configuration.NAME),
                        config.get(Configuration.DESCRIPTION),
                        INPUT_SCHEMA));
        this.vectorStore = config.get(Configuration.VECTOR_STORE);
        this.maxResults = config.get(Configuration.MAX_RESULTS);
        this.resourceContext = context;
    }

    /** Name of the vector store resource to search. */
    public String getVectorStore() {
        return vectorStore;
    }

    /** Maximum number of documents returned per call. */
    public int getMaxResults() {
        return maxResults;
    }

    @Override
    public ToolType getToolType() {
        return ToolType.FUNCTION;
    }

    @Override
    public void open() throws Exception {
        if (resourceContext == null) {
            throw new IllegalStateException("VectorStoreSearchTool requires a ResourceContext.");
        }
        Resource store = resourceContext.getResource(vectorStore, ResourceType.VECTOR_STORE);
        if (!(store instanceof BaseVectorStore)) {
            throw new IllegalArgumentException(
                    "Resource '" + vectorStore + "' must be a vector store.");
        }
        resolvedStore = (BaseVectorStore) store;
    }

    @Override
    public ToolResponse call(ToolParameters parameters) {
        Object query = parameters.getParameter(QUERY_PARAMETER);
        if (!(query instanceof String)) {
            throw new IllegalArgumentException(
                    "VectorStoreSearchTool requires a string 'query' argument.");
        }
        BaseVectorStore store = resolvedStore;
        if (store == null) {
            throw new IllegalStateException(
                    "Vector store '"
                            + vectorStore
                            + "' has not been resolved. "
                            + "Ensure open() is called before calling the tool.");
        }
        List<Document> documents =
                store.query(new VectorStoreQuery((String) query, maxResults)).getDocuments();
        if (documents == null || documents.isEmpty()) {
            return ToolResponse.text(NO_RESULTS_MESSAGE);
        }
        List<Map<String, Object>> results = new ArrayList<>(documents.size());
        for (Document document : documents) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("content", document.getContent());
            entry.put("metadata", document.getMetadata());
            results.add(entry);
        }
        try {
            return ToolResponse.text(MAPPER.writeValueAsString(results));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize search results.", e);
        }
    }
}
