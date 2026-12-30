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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.embedding.model.TestingEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.AdaptiveRetryStrategy;
import software.amazon.awssdk.retries.LegacyRetryStrategy;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.retries.api.RetryStrategy;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.S3VectorsClientBuilder;
import software.amazon.awssdk.services.s3vectors.model.DeleteVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.GetOutputVector;
import software.amazon.awssdk.services.s3vectors.model.GetVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.GetVectorsResponse;
import software.amazon.awssdk.services.s3vectors.model.PutInputVector;
import software.amazon.awssdk.services.s3vectors.model.PutVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.QueryOutputVector;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsRequest;
import software.amazon.awssdk.services.s3vectors.model.QueryVectorsResponse;
import software.amazon.awssdk.services.s3vectors.model.S3VectorsException;
import software.amazon.awssdk.services.s3vectors.model.ServiceUnavailableException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link S3VectorsVectorStore}.
 *
 * <p>Integration tests require an S3 Vectors bucket and index. Set S3V_BUCKET env var to run.
 */
public class S3VectorsVectorStoreTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static final float[] VECTOR = {0.1f, 0.2f, 0.3f};

    private S3VectorsClient client;
    private S3VectorsClientBuilder builder;

    /** Replaces the S3 Vectors SDK client; must be open while a store is created. */
    private MockedStatic<S3VectorsClient> mockSdk() {
        client = mock(S3VectorsClient.class);
        builder = mock(S3VectorsClientBuilder.class, Mockito.RETURNS_SELF);
        when(builder.build()).thenReturn(client);
        when(client.getVectors(any(GetVectorsRequest.class)))
                .thenReturn(GetVectorsResponse.builder().build());
        when(client.queryVectors(any(QueryVectorsRequest.class)))
                .thenReturn(QueryVectorsResponse.builder().build());
        MockedStatic<S3VectorsClient> sdk = Mockito.mockStatic(S3VectorsClient.class);
        sdk.when(S3VectorsClient::builder).thenReturn(builder);
        return sdk;
    }

    private static Map<String, Object> required(Map<String, Object> extra) {
        Map<String, Object> args = new HashMap<>();
        args.put("vector_bucket", "test-bucket");
        args.put("vector_index", "test-index");
        args.putAll(extra);
        return args;
    }

    private static S3VectorsVectorStore store(Map<String, Object> arguments) {
        return store(arguments, NOOP);
    }

    private static S3VectorsVectorStore store(
            Map<String, Object> arguments, ResourceContext context) {
        return new S3VectorsVectorStore(
                new ResourceDescriptor(S3VectorsVectorStore.class.getName(), arguments), context);
    }

    private static ResourceContext embeddings() {
        return TestResourceContexts.fromGetResource(
                (name, type) -> new TestingEmbeddingModelSetup(Map.of("hello", VECTOR)));
    }

    // --- Initialization parameters ---

    @ParameterizedTest
    @MethodSource("invalidArguments")
    void rejectsInvalidArguments(String key, Object value) {
        Map<String, Object> args = required(Map.of());
        if (value == null) {
            args.remove(key);
        } else {
            args.put(key, value);
        }
        try (var sdk = mockSdk()) {
            Throwable error = catchThrowable(() -> store(args));
            assertThat(error)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
            if (value instanceof String && !((String) value).isBlank()) {
                for (Throwable t = error; t != null; t = t.getCause()) {
                    assertThat(String.valueOf(t.getMessage())).doesNotContain((String) value);
                }
            }
            sdk.verifyNoInteractions();
        }
    }

    private static Stream<Arguments> invalidArguments() {
        return Stream.of(
                arguments("vector_bucket", null),
                arguments("vector_index", null),
                arguments("vector_bucket", " \n\t"),
                arguments("vector_index", 42),
                arguments("region", ""),
                arguments("region", 123),
                arguments("embedding_model", "  "),
                arguments("top_k", 5),
                arguments("vector_bucket_name", "my-bucket"),
                arguments("retry_mode", "s3cr\\et\n "),
                arguments("retry_mode", "ADAPTIVE"),
                arguments("max_retries", -1),
                arguments("max_retries", 1.5));
    }

    @Test
    void omittedOptionsLeaveTheClientToTheSdk() {
        try (var sdk = mockSdk()) {
            var store = store(required(Map.of()));
            assertThat(store.getStoreKwargs()).isEmpty();
            // No region, credentials provider or retry override: the AWS SDK resolves them.
            verify(builder).build();
            verifyNoMoreInteractions(builder);
        }
    }

    @Test
    void explicitRegionReachesTheClient() {
        try (var sdk = mockSdk()) {
            store(required(Map.of("region", "eu-west-1")));
            verify(builder).region(Region.EU_WEST_1);
        }
    }

    @Test
    void stabilityMarkers() throws Exception {
        assertThat(
                        S3VectorsVectorStoreConfiguration.class
                                .getAnnotation(Experimental.class)
                                .since())
                .isEqualTo("1.0.0");
        assertThat(
                        ResourceName.VectorStore.class
                                .getField("S3_VECTORS_VECTOR_STORE")
                                .getAnnotation(Experimental.class)
                                .since())
                .isEqualTo("1.0.0");
        assertThat(S3VectorsVectorStoreConfiguration.RESOURCE_NAME)
                .isEqualTo(S3VectorsVectorStore.class.getName());
    }

    // --- Requests ---

    @Test
    void requestsUseConfiguredBucketAndIndexUnlessACallNamesACollection() throws Exception {
        try (var sdk = mockSdk()) {
            var store = store(required(Map.of()));
            Map<String, Object> ignored = Map.of("vector_index", "ignored", "top_k", 7);
            List<Document> docs = List.of(new Document("text", Map.of(), "id-1", VECTOR));

            store.get(List.of("id-1"), "other", null, null, ignored);
            store.get(List.of("id-1"), null, null, null, ignored);
            store.delete(List.of("id-1"), "other", null, ignored);
            store.delete(List.of("id-1"), null, null, ignored);
            store.queryEmbedding(VECTOR, 3, "other", null, ignored);
            store.queryEmbedding(VECTOR, 3, null, null, ignored);
            store.add(docs, "other", ignored);
            store.add(docs, null, ignored);
            store.update(docs, "other", ignored);
            store.update(docs, null, ignored);

            var gets = ArgumentCaptor.forClass(GetVectorsRequest.class);
            verify(client, times(2)).getVectors(gets.capture());
            assertThat(gets.getAllValues())
                    .extracting(GetVectorsRequest::vectorBucketName, GetVectorsRequest::indexName)
                    .containsExactly(
                            tuple("test-bucket", "other"), tuple("test-bucket", "test-index"));

            var deletes = ArgumentCaptor.forClass(DeleteVectorsRequest.class);
            verify(client, times(2)).deleteVectors(deletes.capture());
            assertThat(deletes.getAllValues())
                    .extracting(
                            DeleteVectorsRequest::vectorBucketName, DeleteVectorsRequest::indexName)
                    .containsExactly(
                            tuple("test-bucket", "other"), tuple("test-bucket", "test-index"));

            var queries = ArgumentCaptor.forClass(QueryVectorsRequest.class);
            verify(client, times(2)).queryVectors(queries.capture());
            assertThat(queries.getAllValues())
                    .extracting(
                            QueryVectorsRequest::vectorBucketName,
                            QueryVectorsRequest::indexName,
                            QueryVectorsRequest::topK)
                    .containsExactly(
                            tuple("test-bucket", "other", 3),
                            tuple("test-bucket", "test-index", 3));

            var puts = ArgumentCaptor.forClass(PutVectorsRequest.class);
            verify(client, times(4)).putVectors(puts.capture());
            assertThat(puts.getAllValues())
                    .extracting(PutVectorsRequest::vectorBucketName, PutVectorsRequest::indexName)
                    .containsExactly(
                            tuple("test-bucket", "other"),
                            tuple("test-bucket", "test-index"),
                            tuple("test-bucket", "other"),
                            tuple("test-bucket", "test-index"));
        }
    }

    @Test
    void yamlOptionsReachTheClientAndRequests() throws Exception {
        ResourceDescriptor descriptor = yamlDescriptor();
        assertThat(descriptor.getClazz())
                .isEqualTo(S3VectorsVectorStoreConfiguration.RESOURCE_NAME);
        try (var sdk = mockSdk()) {
            var store = new S3VectorsVectorStore(descriptor, embeddings());
            store.open();
            verify(builder).region(Region.EU_WEST_1);

            store.query(new VectorStoreQuery("hello", 4, null, Map.of("top_k", 9)));

            var query = ArgumentCaptor.forClass(QueryVectorsRequest.class);
            verify(client).queryVectors(query.capture());
            assertThat(query.getValue().vectorBucketName()).isEqualTo("yaml-bucket");
            assertThat(query.getValue().indexName()).isEqualTo("yaml-index");
            assertThat(query.getValue().topK()).isEqualTo(4);
            assertThat(query.getValue().queryVector().float32()).containsExactly(0.1f, 0.2f, 0.3f);
        }
        // Retry options are checked on a real client, as the SDK resolves the strategy.
        try (S3VectorsClient real =
                S3VectorsVectorStore.createClient(
                        new S3VectorsVectorStoreConfiguration(descriptor.getInitialArguments()))) {
            assertThat(real.serviceClientConfiguration().region()).isEqualTo(Region.EU_WEST_1);
            assertThat(retries(real)).isInstanceOf(AdaptiveRetryStrategy.class);
            assertThat(retries(real).maxAttempts()).isEqualTo(3);
        }
    }

    private static ResourceDescriptor yamlDescriptor() throws IOException {
        var yaml = S3VectorsVectorStoreTest.class.getResource("/s3vectors-store.yaml");
        var spec = new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
        return YamlLoader.buildDescriptor(spec, ResourceType.VECTOR_STORE);
    }

    @Test
    void embeddingModelIsOptionalForVectorCalls() throws Exception {
        try (var sdk = mockSdk()) {
            var store = store(required(Map.of()));
            store.open();
            assertThatThrownBy(() -> store.query(new VectorStoreQuery("hello", 1)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("No embedding model");
            assertThat(store.queryEmbedding(VECTOR, 1, null, null, Map.of())).isEmpty();
            verify(client).queryVectors(any(QueryVectorsRequest.class));
        }
    }

    @Test
    void putVectorsIsChunkedAt500Vectors() throws Exception {
        try (var sdk = mockSdk()) {
            var store = store(required(Map.of()));
            List<Document> docs =
                    IntStream.range(0, 1001)
                            .mapToObj(i -> new Document("t" + i, Map.of(), "id-" + i, VECTOR))
                            .collect(Collectors.toList());

            List<String> keys = store.addEmbedding(docs, null, Map.of());

            assertThat(keys).hasSize(1001).startsWith("id-0").endsWith("id-1000");
            var puts = ArgumentCaptor.forClass(PutVectorsRequest.class);
            verify(client, times(3)).putVectors(puts.capture());
            assertThat(puts.getAllValues())
                    .extracting(request -> request.vectors().size())
                    .containsExactly(500, 500, 1);
            assertThat(puts.getAllValues().get(2).vectors())
                    .extracting(PutInputVector::key)
                    .containsExactly("id-1000");
        }
    }

    @Test
    void getByIdsCombinesResultsAcrossBatches() throws Exception {
        try (var sdk = mockSdk()) {
            var store = store(required(Map.of()));
            List<String> ids =
                    IntStream.range(0, 101).mapToObj(i -> "id-" + i).collect(Collectors.toList());
            when(client.getVectors(any(GetVectorsRequest.class)))
                    .thenReturn(
                            GetVectorsResponse.builder()
                                    .vectors(GetOutputVector.builder().key("id-42").build())
                                    .build(),
                            GetVectorsResponse.builder()
                                    .vectors(GetOutputVector.builder().key("id-100").build())
                                    .build());

            assertThat(store.getByIds(ids, "other"))
                    .extracting(Document::getId)
                    .containsExactly("id-42", "id-100");
            var gets = ArgumentCaptor.forClass(GetVectorsRequest.class);
            verify(client, times(2)).getVectors(gets.capture());
            assertThat(gets.getAllValues())
                    .extracting(
                            GetVectorsRequest::keys,
                            GetVectorsRequest::indexName,
                            GetVectorsRequest::returnMetadata)
                    .containsExactly(
                            tuple(ids.subList(0, 100), "other", true),
                            tuple(ids.subList(100, 101), "other", true));
        }
    }

    @Test
    void deleteByIdsSplitsKeysAt500() throws Exception {
        try (var sdk = mockSdk()) {
            var store = store(required(Map.of()));
            List<String> ids =
                    IntStream.range(0, 501).mapToObj(i -> "id-" + i).collect(Collectors.toList());

            store.deleteByIds(ids, "other");

            var deletes = ArgumentCaptor.forClass(DeleteVectorsRequest.class);
            verify(client, times(2)).deleteVectors(deletes.capture());
            assertThat(deletes.getAllValues())
                    .extracting(DeleteVectorsRequest::keys, DeleteVectorsRequest::indexName)
                    .containsExactly(
                            tuple(ids.subList(0, 500), "other"),
                            tuple(ids.subList(500, 501), "other"));
        }
    }

    @Test
    void failedBatchStopsFurtherReadsAndDeletes() throws Exception {
        try (var sdk = mockSdk()) {
            var store = store(required(Map.of()));
            List<String> ids =
                    IntStream.range(0, 1001).mapToObj(i -> "id-" + i).collect(Collectors.toList());
            var failure = S3VectorsException.builder().message("batch failed").build();
            when(client.getVectors(any(GetVectorsRequest.class)))
                    .thenReturn(GetVectorsResponse.builder().build())
                    .thenThrow(failure);
            when(client.deleteVectors(any(DeleteVectorsRequest.class)))
                    .thenReturn(null)
                    .thenThrow(failure);

            assertThat(catchThrowable(() -> store.getByIds(ids))).isSameAs(failure);
            assertThat(catchThrowable(() -> store.deleteByIds(ids))).isSameAs(failure);
            verify(client, times(2)).getVectors(any(GetVectorsRequest.class));
            verify(client, times(2)).deleteVectors(any(DeleteVectorsRequest.class));
        }
    }

    @Test
    void sdkFailuresAreNotRetriedByTheStore() throws Exception {
        // A 503 ServiceUnavailableException was retried five times by the removed RetryExecutor.
        S3VectorsException unavailable =
                (S3VectorsException)
                        ServiceUnavailableException.builder()
                                .message("ServiceUnavailableException")
                                .statusCode(503)
                                .build();
        try (var sdk = mockSdk()) {
            when(client.putVectors(any(PutVectorsRequest.class))).thenThrow(unavailable);
            when(client.getVectors(any(GetVectorsRequest.class))).thenThrow(unavailable);
            when(client.deleteVectors(any(DeleteVectorsRequest.class))).thenThrow(unavailable);
            when(client.queryVectors(any(QueryVectorsRequest.class))).thenThrow(unavailable);
            var store = store(required(Map.of()));
            List<Document> docs = List.of(new Document("text", Map.of(), "id-1", VECTOR));

            assertThat(catchThrowable(() -> store.add(docs, null, Map.of()))).isSameAs(unavailable);
            assertThat(catchThrowable(() -> store.getByIds(List.of("id-1")))).isSameAs(unavailable);
            assertThat(catchThrowable(() -> store.deleteByIds(List.of("id-1"))))
                    .isSameAs(unavailable);
            assertThatThrownBy(() -> store.queryEmbedding(VECTOR, 1, null, null, Map.of()))
                    .isExactlyInstanceOf(RuntimeException.class)
                    .hasMessage("S3 Vectors query failed.")
                    .hasCause(unavailable);

            verify(client).putVectors(any(PutVectorsRequest.class));
            verify(client).getVectors(any(GetVectorsRequest.class));
            verify(client).deleteVectors(any(DeleteVectorsRequest.class));
            verify(client).queryVectors(any(QueryVectorsRequest.class));
        }
    }

    @Test
    void testEmptyAndNullIds() throws Exception {
        try (var sdk = mockSdk()) {
            S3VectorsVectorStore store = store(required(Map.of()));
            Map<String, Object> filters = Map.of("src", "web");

            assertThat(store.getByIds(List.of())).isEmpty();
            assertThat(store.get(List.of(), "docs", filters, 1, Map.of())).isEmpty();
            store.deleteByIds(List.of());
            store.delete(List.of(), "docs", filters, Map.of());

            Assertions.assertThrows(
                    UnsupportedOperationException.class, () -> store.getByFilters(filters));
            Assertions.assertThrows(
                    UnsupportedOperationException.class, () -> store.deleteByFilters(filters));
            Mockito.verifyNoInteractions(client);
        }
    }

    @ParameterizedTest
    @CsvSource({"cosine, 0.5", "euclidean, 0.6666667", "unknown,", ","})
    void testScoresUseQueryResponseMetric(String metric, Float expectedScore) {
        QueryVectorsResponse response =
                QueryVectorsResponse.builder()
                        .distanceMetric(metric)
                        .vectors(
                                QueryOutputVector.builder().key("scored").distance(0.5f).build(),
                                QueryOutputVector.builder().key("unscored").build())
                        .build();

        assertThat(S3VectorsVectorStore.documentsFromQueryResponse(response))
                .extracting(Document::getScore)
                .containsExactly(expectedScore, null);
    }

    // --- AWS SDK retries (real clients; building one makes no network call) ---

    private static RetryStrategy retries(S3VectorsClient client) {
        return client.serviceClientConfiguration()
                .overrideConfiguration()
                .retryStrategy()
                .orElseThrow();
    }

    private static S3VectorsClient client(Map<String, Object> extra) {
        return S3VectorsVectorStore.createClient(
                new S3VectorsVectorStoreConfiguration(required(extra)));
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void omittedRegionAndRetriesUseSdkDefaults() {
        // The system property ends the region chain before it reaches instance metadata.
        String previous = System.setProperty("aws.region", "ap-south-1");
        try (S3VectorsClient sdk = S3VectorsClient.create();
                S3VectorsClient client = client(Map.of())) {
            assertThat(client.serviceClientConfiguration().region()).isEqualTo(Region.AP_SOUTH_1);
            assertThat(retries(client)).isExactlyInstanceOf(retries(sdk).getClass());
            assertThat(retries(client).maxAttempts()).isEqualTo(retries(sdk).maxAttempts());
        } finally {
            restoreProperty("aws.region", previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"standard", "legacy", "in-region"})
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void maxRetriesKeepsTheRetryModeTheSdkResolves(String defaultsMode) {
        String previous = System.setProperty("aws.defaultsMode", defaultsMode);
        try (S3VectorsClient sdk = S3VectorsClient.builder().region(Region.US_WEST_2).build();
                S3VectorsClient client = client(Map.of("region", "us-west-2", "max_retries", 0))) {
            assertThat(retries(client)).isExactlyInstanceOf(retries(sdk).getClass());
            assertThat(retries(client).maxAttempts()).isOne();
        } finally {
            restoreProperty("aws.defaultsMode", previous);
        }
    }

    @Test
    void retryModeAloneKeepsTheSdkAttemptLimit() {
        try (S3VectorsClient sdk =
                        S3VectorsClient.builder()
                                .region(Region.US_WEST_2)
                                .overrideConfiguration(c -> c.retryStrategy(RetryMode.LEGACY))
                                .build();
                S3VectorsClient client =
                        client(Map.of("region", "us-west-2", "retry_mode", "legacy"))) {
            assertThat(retries(client)).isInstanceOf(LegacyRetryStrategy.class);
            assertThat(retries(client).maxAttempts()).isEqualTo(retries(sdk).maxAttempts());
        }
    }

    static Stream<Arguments> retryModes() {
        return Stream.of(
                arguments("standard", StandardRetryStrategy.class, 2, 3),
                arguments("adaptive", AdaptiveRetryStrategy.class, 5, 6),
                arguments(
                        "legacy", LegacyRetryStrategy.class, Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @ParameterizedTest
    @MethodSource("retryModes")
    void retryModeAndMaxRetriesReachTheClient(
            String mode, Class<? extends RetryStrategy> type, int maxRetries, int attempts) {
        try (S3VectorsClient client =
                client(
                        Map.of(
                                "region",
                                "us-east-1",
                                "retry_mode",
                                mode,
                                "max_retries",
                                maxRetries))) {
            assertThat(retries(client)).isInstanceOf(type);
            assertThat(retries(client).maxAttempts()).isEqualTo(attempts);
        }
    }

    // --- Integration tests (require real S3 Vectors bucket) ---

    private static BaseVectorStore store;

    private static Resource getResource(String name, ResourceType type) {
        return new TestingEmbeddingModelSetup(
                Map.of(
                        "Test document one", new float[] {0.1f, 0.2f, 0.3f, 0.4f, 0.5f},
                        "Test document two", new float[] {0.5f, 0.4f, 0.3f, 0.2f, 0.1f}));
    }

    @BeforeAll
    static void initialize() throws Exception {
        String bucket = System.getenv("S3V_BUCKET");
        if (bucket == null) return;
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(S3VectorsVectorStore.class.getName())
                        .addInitialArgument("embedding_model", "emb")
                        .addInitialArgument("vector_bucket", bucket)
                        .addInitialArgument(
                                "vector_index",
                                System.getenv().getOrDefault("S3V_INDEX", "test-index"))
                        .addInitialArgument(
                                "region", System.getenv().getOrDefault("AWS_REGION", "us-east-1"))
                        .build();
        store =
                new S3VectorsVectorStore(
                        desc,
                        TestResourceContexts.fromGetResource(
                                S3VectorsVectorStoreTest::getResource));
        store.open();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3V_BUCKET", matches = ".+")
    @DisplayName("Document add and get")
    void testDocumentAddAndGet() throws Exception {
        List<Document> docs = new ArrayList<>();
        docs.add(new Document("Test document one", Map.of("src", "test"), "s3v-doc1"));
        docs.add(new Document("Test document two", Map.of("src", "test"), "s3v-doc2"));
        store.add(docs, null, Collections.emptyMap());

        List<Document> retrieved =
                store.get(
                        List.of("s3v-doc1", "s3v-doc2"), null, null, null, Collections.emptyMap());
        Assertions.assertEquals(2, retrieved.size());

        store.delete(List.of("s3v-doc1", "s3v-doc2"), null, null, Collections.emptyMap());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3V_BUCKET", matches = ".+")
    @DisplayName("queryEmbedding with filters restricts to matching metadata")
    void testQueryEmbeddingWithFilters() throws Exception {
        // The S3 Vectors SDK accepts a metadata equality filter directly; verify the unified
        // filters DSL routes through it.
        List<Document> docs =
                List.of(
                        new Document(
                                "Test document one", Map.of("user_id", "alice"), "s3v-flt-alice"),
                        new Document("Test document two", Map.of("user_id", "bob"), "s3v-flt-bob"));
        store.add(docs, null, Collections.emptyMap());

        List<Document> hits =
                store.queryEmbedding(
                        new float[] {0.1f, 0.2f, 0.3f, 0.4f, 0.5f},
                        5,
                        null,
                        Map.of("user_id", "alice"),
                        Collections.emptyMap());
        Assertions.assertFalse(hits.isEmpty());
        Assertions.assertTrue(
                hits.stream().allMatch(d -> "alice".equals(d.getMetadata().get("user_id"))));

        store.delete(List.of("s3v-flt-alice", "s3v-flt-bob"), null, null, Collections.emptyMap());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3V_BUCKET", matches = ".+")
    @DisplayName("update overwrites the existing vector in place")
    void testUpdateOverwritesExistingVector() throws Exception {
        // PutVectors is upsert-by-key, so update should replace the existing vector at the
        // same id with the new content/metadata.
        store.add(
                List.of(new Document("Test document one", Map.of("v", "1"), "s3v-upd")),
                null,
                Collections.emptyMap());

        store.update(
                List.of(new Document("Test document two", Map.of("v", "2"), "s3v-upd")),
                null,
                Collections.emptyMap());

        List<Document> after =
                store.get(List.of("s3v-upd"), null, null, null, Collections.emptyMap());
        Assertions.assertEquals(1, after.size());
        Assertions.assertEquals("2", after.get(0).getMetadata().get("v"));

        store.delete(List.of("s3v-upd"), null, null, Collections.emptyMap());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "S3V_BUCKET", matches = ".+")
    @DisplayName("queryEmbedding populates Document.score; get leaves it null")
    void testQueryEmbeddingPopulatesScore() throws Exception {
        float[] query = {0.1f, 0.2f, 0.3f, 0.4f, 0.5f};
        store.addEmbedding(
                List.of(
                        new Document(
                                "Test document one",
                                Map.of("src", "score-test"),
                                "s3v-score",
                                query)),
                null,
                Collections.emptyMap());

        List<Document> hits =
                store.queryEmbedding(
                        query, 5, null, Map.of("src", "score-test"), Collections.emptyMap());
        assertThat(hits).extracting(Document::getId).containsExactly("s3v-score");
        assertThat(hits.get(0).getScore()).isCloseTo(1.0f, within(1e-5f));

        // GetVectors carries no relevance score.
        List<Document> byId =
                store.get(List.of("s3v-score"), null, null, null, Collections.emptyMap());
        Assertions.assertEquals(1, byId.size());
        Assertions.assertNull(byId.get(0).getScore());

        store.delete(List.of("s3v-score"), null, null, Collections.emptyMap());
    }
}
