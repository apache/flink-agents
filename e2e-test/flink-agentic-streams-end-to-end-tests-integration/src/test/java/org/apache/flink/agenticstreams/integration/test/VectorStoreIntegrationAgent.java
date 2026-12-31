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

package org.apache.flink.agenticstreams.integration.test;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.annotation.EmbeddingModelConnection;
import org.apache.flink.agenticstreams.api.annotation.EmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.annotation.VectorStore;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ContextRetrievalRequestEvent;
import org.apache.flink.agenticstreams.api.event.ContextRetrievalResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.vectorstores.Document;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class VectorStoreIntegrationAgent extends Agent {
    public static final String OLLAMA_MODEL = "nomic-embed-text";

    @EmbeddingModelConnection
    public static ResourceDescriptor embeddingConnection() {
        final String provider = System.getProperty("MODEL_PROVIDER", "OLLAMA");
        if (provider.equals("OLLAMA")) {
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.EmbeddingModel.OLLAMA_CONNECTION)
                    .addInitialArgument("host", "http://localhost:11434")
                    .build();
        } else {
            throw new RuntimeException(String.format("Unknown model provider %s", provider));
        }
    }

    @EmbeddingModelSetup
    public static ResourceDescriptor embeddingModel() {
        String provider = System.getProperty("MODEL_PROVIDER", "OLLAMA");
        if (provider.equals("OLLAMA")) {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.OLLAMA_SETUP)
                    .addInitialArgument("connection", "embeddingConnection")
                    .addInitialArgument("model", OLLAMA_MODEL)
                    .build();
        } else {
            throw new RuntimeException(String.format("Unknown model provider %s", provider));
        }
    }

    @VectorStore
    public static ResourceDescriptor vectorStore() {
        final String provider = System.getProperty("VECTOR_STORE_PROVIDER", "ELASTICSEARCH");
        if (provider.equals("ELASTICSEARCH")) {
            final ResourceDescriptor.Builder builder =
                    ResourceDescriptor.Builder.newBuilder(
                                    ResourceName.VectorStore.ELASTICSEARCH_VECTOR_STORE)
                            .addInitialArgument("embedding_model", "embeddingModel")
                            .addInitialArgument("host", envOr("ES_HOST", null))
                            .addInitialArgument("index", envOr("ES_INDEX", null))
                            .addInitialArgument("dims", Integer.parseInt(envOr("ES_DIMS", "768")))
                            .addInitialArgument("vector_field", envOr("ES_VECTOR_FIELD", null));

            final String username = System.getenv("ES_USERNAME");
            final String password = System.getenv("ES_PASSWORD");
            if (username != null && password != null) {
                builder.addInitialArgument("username", username)
                        .addInitialArgument("password", password);
            }

            return builder.build();
        } else if (provider.equals("PGVECTOR")) {
            // Table name and dimensionality come from the test; the pgvector container from
            // tools/docker/pgvector uses the postgres/postgres role by default.
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.VectorStore.PGVECTOR_VECTOR_STORE)
                    .addInitialArgument("embedding_model", "embeddingModel")
                    .addInitialArgument("uri", requiredEnvOrProperty("PGVECTOR_URI"))
                    .addInitialArgument("username", envOr("PGVECTOR_USERNAME", "postgres"))
                    .addInitialArgument("password", envOr("PGVECTOR_PASSWORD", "postgres"))
                    // A system property on purpose: VectorStoreIntegrationTest hands over the
                    // throwaway table it seeds and drops, and no exported variable may redirect
                    // the job elsewhere.
                    .addInitialArgument(
                            "collection", System.getProperty("PGVECTOR_COLLECTION", "fa_e2e_docs"))
                    .addInitialArgument("dims", Integer.parseInt(envOr("PGVECTOR_DIMS", "768")))
                    .build();
        } else {
            throw new RuntimeException(String.format("Unknown vector store provider %s", provider));
        }
    }

    /** Environment variable first, then system property, then the default. */
    static String envOr(String key, String defaultValue) {
        String value = System.getenv(key);
        if (value == null || value.isEmpty()) {
            value = System.getProperty(key);
        }
        return value == null || value.isEmpty() ? defaultValue : value;
    }

    /** Same lookup as the test, so the job and its setup point at the same database. */
    static String requiredEnvOrProperty(String key) {
        String value = envOr(key, "");
        if (value.isEmpty()) {
            throw new IllegalStateException(key + " is not set");
        }
        return value;
    }

    @Action(EventType.InputEvent)
    public static void inputEvent(Event event, RunnerContext ctx) {
        InputEvent inputEvent = InputEvent.fromEvent(event);
        final String input = (String) inputEvent.getInput();

        ctx.sendEvent(new ContextRetrievalRequestEvent(input, "vectorStore"));
    }

    @Action(EventType.ContextRetrievalResponseEvent)
    public static void contextRetrievalResponseEvent(Event event, RunnerContext ctx) {
        ContextRetrievalResponseEvent responseEvent =
                ContextRetrievalResponseEvent.fromEvent(event);
        final List<Document> documents = responseEvent.getDocuments();

        Map<String, Object> result = new HashMap<>();
        try {
            // Basic validations similar in spirit to EmbeddingIntegrationAgent
            if (documents == null) {
                throw new AssertionError("Vector store returned null documents list");
            }

            if (documents.isEmpty()) {
                throw new AssertionError("Vector store returned empty documents list");
            }

            int idx = 0;
            for (Document doc : documents) {
                if (doc == null) {
                    throw new AssertionError("Document entry is null");
                }

                final String content = doc.getContent();
                if (content == null || content.trim().isEmpty()) {
                    throw new AssertionError(String.format("Document[%d] content is empty", idx));
                }

                // ID can be optional, but when present it must be non-empty
                if (doc.getId() != null && doc.getId().trim().isEmpty()) {
                    throw new AssertionError(String.format("Document[%d] id is empty string", idx));
                }
                idx++;
            }

            result.put("test_status", "PASSED");
            result.put("retrieved_count", documents.size());
            // Include preview of first doc
            Document first = documents.get(0);
            result.put("first_doc_id", first.getId());
            result.put(
                    "first_doc_preview",
                    first.getContent().substring(0, Math.min(50, first.getContent().length())));

            ctx.sendEvent(new OutputEvent(result));
            System.out.printf("[TEST] Vector store retrieval PASSED, count=%d%n", documents.size());
        } catch (Exception e) {
            result.put("test_status", "FAILED");
            result.put("error", e.getMessage());
            ctx.sendEvent(new OutputEvent(result));
            System.err.printf("[TEST] Vector store retrieval FAILED: %s%n", e.getMessage());
            throw e;
        }
    }
}
