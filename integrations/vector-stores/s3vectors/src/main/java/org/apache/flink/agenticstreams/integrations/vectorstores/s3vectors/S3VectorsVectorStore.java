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

package org.apache.flink.agenticstreams.integrations.vectorstores.s3vectors;

import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.SearchScoreConversions;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.api.RetryStrategy;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.S3VectorsClientBuilder;
import software.amazon.awssdk.services.s3vectors.model.DeleteVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.DistanceMetric;
import software.amazon.awssdk.services.s3vectors.model.GetOutputVector;
import software.amazon.awssdk.services.s3vectors.model.GetVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.GetVectorsResponse;
import software.amazon.awssdk.services.s3vectors.model.PutInputVector;
import software.amazon.awssdk.services.s3vectors.model.PutVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.QueryOutputVector;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsResponse;
import software.amazon.awssdk.services.s3vectors.model.VectorData;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.apache.flink.agenticstreams.integrations.vectorstores.s3vectors.S3VectorsVectorStoreConfiguration.MAX_RETRIES;
import static org.apache.flink.agenticstreams.integrations.vectorstores.s3vectors.S3VectorsVectorStoreConfiguration.REGION;
import static org.apache.flink.agenticstreams.integrations.vectorstores.s3vectors.S3VectorsVectorStoreConfiguration.VECTOR_BUCKET;
import static org.apache.flink.agenticstreams.integrations.vectorstores.s3vectors.S3VectorsVectorStoreConfiguration.VECTOR_INDEX;

/**
 * Amazon S3 Vectors vector store for flink-agents.
 *
 * <p>Uses the S3 Vectors SDK for PutVectors/QueryVectors/GetVectors/DeleteVectors. PutVectors calls
 * are chunked at 500 vectors per request (API limit). Credentials come from the AWS SDK default
 * credentials chain, and failed SDK calls are retried only by the AWS SDK.
 *
 * <p>Parameters are declared in {@link S3VectorsVectorStoreConfiguration}:
 *
 * <ul>
 *   <li><b>embedding_model</b> (optional): resource name for embedding text
 *   <li><b>vector_bucket</b> (required): non-blank S3 Vectors bucket name
 *   <li><b>vector_index</b> (required): non-blank index used when a call names no collection; a
 *       call's collection selects another index in the bucket
 *   <li><b>region</b> (optional): non-blank AWS region; when omitted, the AWS SDK resolves it (for
 *       example from {@code AWS_REGION})
 *   <li><b>max_retries</b> (optional): non-negative number of retries the AWS SDK makes after the
 *       first attempt; when omitted, the AWS SDK determines the maximum number of attempts
 *   <li><b>retry_mode</b> (optional): AWS SDK retry mode, one of {@code standard}, {@code adaptive}
 *       or {@code legacy}; when omitted, the mode the SDK resolves applies
 * </ul>
 *
 * <p>Unknown parameters are rejected. A query returns at most {@code limit} results; extra request
 * arguments are ignored.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @VectorStore
 * public static ResourceDescriptor s3VectorsStore() {
 *     return ResourceDescriptor.Builder.newBuilder(S3VectorsVectorStore.class.getName())
 *             .addInitialArgument("embedding_model", "bedrockEmbeddingSetup")
 *             .addInitialArgument("vector_bucket", "my-vector-bucket")
 *             .addInitialArgument("vector_index", "my-index")
 *             .addInitialArgument("region", "us-east-1")
 *             .build();
 * }
 * }</pre>
 */
public class S3VectorsVectorStore extends BaseVectorStore {

    private static final int MAX_PUT_VECTORS_BATCH = 500;
    private static final int MAX_GET_VECTORS_BATCH = 100;
    private static final int MAX_DELETE_VECTORS_BATCH = 500;

    private final S3VectorsClient client;
    private final String vectorBucket;
    private final String vectorIndex;

    /**
     * Creates a store from its declared initialization parameters.
     *
     * @throws IllegalArgumentException if a parameter is unknown, missing or has an invalid value
     */
    public S3VectorsVectorStore(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                new S3VectorsVectorStoreConfiguration(descriptor.getInitialArguments()),
                resourceContext);
    }

    private S3VectorsVectorStore(
            S3VectorsVectorStoreConfiguration config, ResourceContext resourceContext) {
        super(config, resourceContext);
        this.vectorBucket = config.get(VECTOR_BUCKET);
        this.vectorIndex = config.get(VECTOR_INDEX);
        this.client = createClient(config);
    }

    static S3VectorsClient createClient(S3VectorsVectorStoreConfiguration config) {
        S3VectorsClientBuilder builder = S3VectorsClient.builder();
        String region = config.get(REGION);
        if (region != null) {
            builder.region(Region.of(region));
        }
        RetryMode mode = config.retryMode();
        if (mode != null) {
            builder.overrideConfiguration(override -> override.retryStrategy(mode));
        }
        Integer retries = config.get(MAX_RETRIES);
        if (retries != null) {
            int attempts = (int) Math.min((long) retries + 1, Integer.MAX_VALUE);
            // A builder-level retry override can reset the mode selected by AWS_DEFAULTS_MODE.
            // A plugin sees the resolved strategy and changes only its attempt limit.
            builder.addPlugin(
                    clientConfig -> {
                        ClientOverrideConfiguration override = clientConfig.overrideConfiguration();
                        RetryStrategy strategy = override.retryStrategy().orElseThrow();
                        clientConfig.overrideConfiguration(
                                override.toBuilder()
                                        .retryStrategy(
                                                strategy.toBuilder().maxAttempts(attempts).build())
                                        .build());
                    });
        }
        return builder.build();
    }

    @Override
    public void close() throws Exception {
        this.client.close();
    }

    /** Returns no defaults: S3 Vectors takes no per-request options. */
    @Override
    public Map<String, Object> getStoreKwargs() {
        return Map.of();
    }

    @Override
    public List<Document> get(
            @Nullable List<String> ids,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            @Nullable Integer limit,
            Map<String, Object> extraArgs)
            throws IOException {
        if (ids == null) {
            throw new UnsupportedOperationException(
                    "S3 Vectors get-all is not implemented; explicit ids are required.");
        }
        if (ids.isEmpty()) {
            return List.of();
        }
        String idx = collection != null ? collection : vectorIndex;

        List<Document> docs = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += MAX_GET_VECTORS_BATCH) {
            List<String> batch = ids.subList(i, Math.min(i + MAX_GET_VECTORS_BATCH, ids.size()));
            GetVectorsResponse response =
                    client.getVectors(
                            GetVectorsRequest.builder()
                                    .vectorBucketName(vectorBucket)
                                    .indexName(idx)
                                    .keys(batch)
                                    .returnMetadata(true)
                                    .build());
            for (GetOutputVector v : response.vectors()) {
                // GetVectors has no relevance score; leave Document.score null.
                docs.add(toDocument(v.key(), v.metadata(), null));
            }
        }
        return docs;
    }

    /** Deletes in batches. A failed request does not roll back earlier successful batches. */
    @Override
    public void delete(
            @Nullable List<String> ids,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> extraArgs)
            throws IOException {
        if (ids == null) {
            throw new UnsupportedOperationException(
                    "S3 Vectors delete-all is not implemented; explicit ids are required.");
        }
        if (ids.isEmpty()) {
            return;
        }
        String idx = collection != null ? collection : vectorIndex;
        for (int i = 0; i < ids.size(); i += MAX_DELETE_VECTORS_BATCH) {
            List<String> batch = ids.subList(i, Math.min(i + MAX_DELETE_VECTORS_BATCH, ids.size()));
            client.deleteVectors(
                    DeleteVectorsRequest.builder()
                            .vectorBucketName(vectorBucket)
                            .indexName(idx)
                            .keys(batch)
                            .build());
        }
    }

    @Override
    public List<Document> queryEmbedding(
            float[] embedding,
            int limit,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> args) {
        try {
            String idx = collection != null ? collection : vectorIndex;

            List<Float> queryVector = new ArrayList<>(embedding.length);
            for (float v : embedding) {
                queryVector.add(v);
            }

            QueryVectorsRequest.Builder builder =
                    QueryVectorsRequest.builder()
                            .vectorBucketName(vectorBucket)
                            .indexName(idx)
                            .queryVector(VectorData.fromFloat32(queryVector))
                            .topK(limit)
                            .returnMetadata(true)
                            .returnDistance(true);
            software.amazon.awssdk.core.document.Document filterDoc = filtersToAwsDocument(filters);
            if (filterDoc != null) {
                builder.filter(filterDoc);
            }

            return documentsFromQueryResponse(client.queryVectors(builder.build()));
        } catch (Exception e) {
            throw new RuntimeException("S3 Vectors query failed.", e);
        }
    }

    static List<Document> documentsFromQueryResponse(QueryVectorsResponse response) {
        DistanceMetric metric = response.distanceMetric();
        List<Document> docs = new ArrayList<>(response.vectors().size());
        for (QueryOutputVector hit : response.vectors()) {
            Float score = null;
            if (metric == DistanceMetric.COSINE) {
                score = SearchScoreConversions.oneMinus(hit.distance());
            } else if (metric == DistanceMetric.EUCLIDEAN) {
                score = SearchScoreConversions.reciprocalOfOnePlus(hit.distance());
            }
            docs.add(toDocument(hit.key(), hit.metadata(), score));
        }
        return docs;
    }

    @Override
    public List<String> addEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        String idx = collection != null ? collection : vectorIndex;
        List<String> allKeys = new ArrayList<>();

        List<PutInputVector> allVectors = new ArrayList<>();
        for (Document doc : documents) {
            String key = doc.getId() != null ? doc.getId() : UUID.randomUUID().toString();
            allKeys.add(key);

            List<Float> embeddingList = new ArrayList<>();
            if (doc.getEmbedding() != null) {
                for (float v : doc.getEmbedding()) {
                    embeddingList.add(v);
                }
            }

            Map<String, software.amazon.awssdk.core.document.Document> metaMap =
                    new LinkedHashMap<>();
            metaMap.put(
                    "source_text",
                    software.amazon.awssdk.core.document.Document.fromString(doc.getContent()));
            if (doc.getMetadata() != null) {
                doc.getMetadata()
                        .forEach(
                                (k, v) ->
                                        metaMap.put(
                                                k,
                                                software.amazon.awssdk.core.document.Document
                                                        .fromString(String.valueOf(v))));
            }

            allVectors.add(
                    PutInputVector.builder()
                            .key(key)
                            .data(VectorData.fromFloat32(embeddingList))
                            .metadata(
                                    software.amazon.awssdk.core.document.Document.fromMap(metaMap))
                            .build());
        }

        for (int i = 0; i < allVectors.size(); i += MAX_PUT_VECTORS_BATCH) {
            List<PutInputVector> batch =
                    allVectors.subList(i, Math.min(i + MAX_PUT_VECTORS_BATCH, allVectors.size()));
            client.putVectors(
                    PutVectorsRequest.builder()
                            .vectorBucketName(vectorBucket)
                            .indexName(idx)
                            .vectors(batch)
                            .build());
        }
        return allKeys;
    }

    private static Document toDocument(
            String key,
            software.amazon.awssdk.core.document.Document metadata,
            @Nullable Float score) {
        Map<String, Object> metaMap = new HashMap<>();
        String content = "";
        if (metadata != null && metadata.isMap()) {
            metadata.asMap()
                    .forEach(
                            (k, v) -> {
                                if (v.isString()) {
                                    metaMap.put(k, v.asString());
                                }
                            });
            content = metaMap.getOrDefault("source_text", "").toString();
        }
        return new Document(content, metaMap, key, null, score);
    }

    /**
     * Translate the unified equality-only filter DSL into the S3 Vectors metadata filter document,
     * which is itself a flat map of {@code key -> value}. Returns {@code null} when there is
     * nothing to filter on so callers can skip the filter clause entirely.
     */
    @Nullable
    private static software.amazon.awssdk.core.document.Document filtersToAwsDocument(
            @Nullable Map<String, Object> filters) {
        if (filters == null || filters.isEmpty()) {
            return null;
        }
        Map<String, software.amazon.awssdk.core.document.Document> doc = new LinkedHashMap<>();
        filters.forEach(
                (k, v) ->
                        doc.put(
                                k,
                                software.amazon.awssdk.core.document.Document.fromString(
                                        String.valueOf(v))));
        return software.amazon.awssdk.core.document.Document.fromMap(doc);
    }

    @Override
    public void updateEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        // S3 Vectors PutVectors is upsert-by-key, so the addEmbedding path doubles as update.
        // BaseVectorStore.update() already enforces that every Document carries an id, so
        // addEmbedding will not generate keys here.
        addEmbedding(documents, collection, extraArgs);
    }
}
