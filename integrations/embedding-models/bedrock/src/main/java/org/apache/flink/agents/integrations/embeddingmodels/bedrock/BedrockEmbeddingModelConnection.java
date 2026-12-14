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

package org.apache.flink.agents.integrations.embeddingmodels.bedrock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.flink.agents.api.RetryExecutor;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelConnection;
import org.apache.flink.agents.api.embedding.model.EmbeddingModelUtils;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.embedding.model.EmbeddingTokenUsage;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.annotation.VisibleForTesting;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.apache.flink.agents.integrations.embeddingmodels.bedrock.BedrockEmbeddingConnectionConfiguration.EMBED_CONCURRENCY;
import static org.apache.flink.agents.integrations.embeddingmodels.bedrock.BedrockEmbeddingConnectionConfiguration.MAX_RETRIES;
import static org.apache.flink.agents.integrations.embeddingmodels.bedrock.BedrockEmbeddingConnectionConfiguration.REGION;

/**
 * Bedrock embedding model connection using Amazon Titan Text Embeddings V2.
 *
 * <p>Uses the InvokeModel API to generate embeddings. Supports configurable dimensions (256, 512,
 * or 1024) and normalization. Since Titan V2 processes one text per API call, batch embedding is
 * parallelized via a configurable thread pool.
 *
 * <p>Connection parameters are declared in {@link BedrockEmbeddingConnectionConfiguration}:
 *
 * <ul>
 *   <li><b>region</b> (optional): non-blank AWS region, default us-east-1
 *   <li><b>embed_concurrency</b> (optional): positive thread pool size for parallel embedding,
 *       default 4
 *   <li><b>max_retries</b> (optional): non-negative number of retries after a throttled, model
 *       (424), server (5xx) or network error, default 5; the AWS SDK does not retry on its own
 * </ul>
 *
 * <p>Unknown parameters are rejected.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @EmbeddingModelConnection
 * public static ResourceDescriptor bedrockEmbedding() {
 *     return ResourceDescriptor.Builder.newBuilder(BedrockEmbeddingModelConnection.class.getName())
 *             .addInitialArgument("region", "us-east-1")
 *             .addInitialArgument("embed_concurrency", 8)
 *             .build();
 * }
 * }</pre>
 */
public class BedrockEmbeddingModelConnection extends BaseEmbeddingModelConnection {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final BedrockRuntimeClient client;
    private final ExecutorService embedPool;
    private final RetryExecutor retryExecutor;

    /**
     * Creates a connection from its declared initialization parameters.
     *
     * @throws IllegalArgumentException if a parameter is unknown or has an invalid value
     */
    public BedrockEmbeddingModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                BedrockEmbeddingConnectionConfiguration.fromArguments(
                        descriptor.getInitialArguments()));
    }

    private BedrockEmbeddingModelConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            BedrockEmbeddingConnectionConfiguration config) {
        this(
                descriptor,
                resourceContext,
                createClient(config.get(REGION)),
                Executors.newFixedThreadPool(config.get(EMBED_CONCURRENCY)),
                createRetryExecutor(config.get(MAX_RETRIES)));
    }

    BedrockEmbeddingModelConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            BedrockRuntimeClient client,
            ExecutorService embedPool,
            RetryExecutor retryExecutor) {
        super(descriptor, resourceContext);
        this.client = client;
        this.embedPool = embedPool;
        this.retryExecutor = retryExecutor;
    }

    private static BedrockRuntimeClient createClient(String region) {
        // Retries are owned by the RetryExecutor, so max_retries is the whole retry budget.
        return BedrockRuntimeClient.builder()
                .region(Region.of(region))
                .credentialsProvider(DefaultCredentialsProvider.create())
                .overrideConfiguration(
                        ClientOverrideConfiguration.builder()
                                .retryStrategy(AwsRetryStrategy.doNotRetry())
                                .build())
                .build();
    }

    private static RetryExecutor createRetryExecutor(int maxRetries) {
        return RetryExecutor.builder()
                .maxRetries(maxRetries)
                .initialBackoffMs(200)
                .retryablePredicate(BedrockEmbeddingModelConnection::isRetryable)
                .build();
    }

    private EmbeddingResult<float[]> embedText(
            String text, String model, Map<String, Object> parameters) {
        Integer dimensions = (Integer) parameters.get("dimensions");

        ObjectNode body = MAPPER.createObjectNode();
        body.put("inputText", text);
        if (dimensions != null) {
            body.put("dimensions", dimensions);
        }
        body.put("normalize", true);

        InvokeModelResponse response =
                retryExecutor.execute(
                        () ->
                                client.invokeModel(
                                        InvokeModelRequest.builder()
                                                .modelId(model)
                                                .contentType("application/json")
                                                .body(SdkBytes.fromUtf8String(body.toString()))
                                                .build()),
                        "BedrockEmbed");

        try {
            JsonNode result = MAPPER.readTree(response.body().asUtf8String());
            JsonNode embeddingNode = result.get("embedding");
            float[] embedding = new float[embeddingNode.size()];
            for (int i = 0; i < embeddingNode.size(); i++) {
                embedding[i] = (float) embeddingNode.get(i).asDouble();
            }
            return new EmbeddingResult<>(embedding, extractTokenUsage(result));
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse Bedrock embedding response.", e);
        }
    }

    private static EmbeddingTokenUsage extractTokenUsage(JsonNode result) {
        JsonNode inputTokenCount = result.get("inputTextTokenCount");
        if (inputTokenCount == null || !inputTokenCount.isNumber()) {
            return null;
        }
        long tokens = inputTokenCount.asLong();
        return new EmbeddingTokenUsage(tokens, tokens);
    }

    /**
     * Whether a failed request is retried: throttling (429), model errors (424), server errors
     * (5xx), and client-side failures caused by network I/O.
     */
    @VisibleForTesting
    static boolean isRetryable(Exception e) {
        if (e instanceof SdkServiceException) {
            SdkServiceException service = (SdkServiceException) e;
            return service.isThrottlingException()
                    || service.statusCode() == 424
                    || service.statusCode() >= 500;
        }
        for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The parameters must include a non-blank string named {@code model}. Default models are
     * supplied by the setup.
     */
    @Override
    public EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
        List<String> texts =
                EmbeddingModelUtils.requireTextInputs(blocks, "BedrockEmbeddingModelConnection");
        Object value = parameters.get("model");
        if (!(value instanceof String) || ((String) value).isBlank()) {
            throw new IllegalArgumentException(
                    "Bedrock embedding requires a non-empty 'model' in the call parameters.");
        }
        String model = (String) value;
        if (texts.size() <= 1) {
            List<float[]> results = new ArrayList<>(texts.size());
            EmbeddingTokenUsage totalUsage = null;
            for (String text : texts) {
                EmbeddingResult<float[]> result = embedText(text, model, parameters);
                results.add(result.getEmbeddings());
                totalUsage = mergeUsage(totalUsage, result.getTokenUsage());
            }
            return new EmbeddingResult<>(results, totalUsage);
        }
        @SuppressWarnings("unchecked")
        CompletableFuture<EmbeddingResult<float[]>>[] futures =
                texts.stream()
                        .map(
                                text ->
                                        CompletableFuture.supplyAsync(
                                                () -> embedText(text, model, parameters),
                                                embedPool))
                        .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(futures).join();
        List<float[]> results = new ArrayList<>(texts.size());
        EmbeddingTokenUsage totalUsage = null;
        for (CompletableFuture<EmbeddingResult<float[]>> f : futures) {
            EmbeddingResult<float[]> result = f.join();
            results.add(result.getEmbeddings());
            totalUsage = mergeUsage(totalUsage, result.getTokenUsage());
        }
        return new EmbeddingResult<>(results, totalUsage);
    }

    private static EmbeddingTokenUsage mergeUsage(
            EmbeddingTokenUsage left, EmbeddingTokenUsage right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return new EmbeddingTokenUsage(
                left.getPromptTokens() + right.getPromptTokens(),
                left.getTotalTokens() + right.getTotalTokens());
    }

    @Override
    public void close() throws Exception {
        this.embedPool.shutdown();
        this.client.close();
    }

    @VisibleForTesting
    BedrockRuntimeClient client() {
        return client;
    }

    @VisibleForTesting
    ExecutorService embedPool() {
        return embedPool;
    }

    @VisibleForTesting
    RetryExecutor retryExecutor() {
        return retryExecutor;
    }
}
