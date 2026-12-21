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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelConnection;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.yaml.YamlLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.AdaptiveRetryStrategy;
import software.amazon.awssdk.retries.LegacyRetryStrategy;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.retries.api.RetryStrategy;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Tests for {@link BedrockEmbeddingModelConnection} and {@link BedrockEmbeddingModelSetup}. */
class BedrockEmbeddingModelTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static ResourceDescriptor connDescriptor(String region) {
        ResourceDescriptor.Builder b =
                ResourceDescriptor.Builder.newBuilder(
                        BedrockEmbeddingModelConnection.class.getName());
        if (region != null) b.addInitialArgument("region", region);
        return b.build();
    }

    @Test
    @DisplayName(
            "Without region or max_retries, the AWS SDK resolves the region and keeps its retries")
    void testConnectionDefaults() throws Exception {
        String previous = System.getProperty("aws.region");
        System.setProperty("aws.region", "ap-south-1");
        BedrockEmbeddingModelConnection conn;
        try {
            conn = new BedrockEmbeddingModelConnection(connDescriptor(null), NOOP);
        } finally {
            if (previous == null) {
                System.clearProperty("aws.region");
            } else {
                System.setProperty("aws.region", previous);
            }
        }
        try (BedrockRuntimeClient sdkDefault =
                BedrockRuntimeClient.builder().region(Region.AP_SOUTH_1).build()) {
            assertThat(conn).isInstanceOf(BaseEmbeddingModelConnection.class);
            assertThat(conn.client().serviceClientConfiguration().region())
                    .isEqualTo(Region.AP_SOUTH_1);
            assertThat(((ThreadPoolExecutor) conn.embedPool()).getCorePoolSize()).isEqualTo(4);
            assertThat(maxAttempts(conn.client())).isEqualTo(maxAttempts(sdkDefault));
        } finally {
            conn.close();
        }
    }

    private static RetryStrategy retryStrategy(BedrockRuntimeClient client) {
        return client.serviceClientConfiguration()
                .overrideConfiguration()
                .retryStrategy()
                .orElseThrow();
    }

    private static int maxAttempts(BedrockRuntimeClient client) {
        return retryStrategy(client).maxAttempts();
    }

    @Test
    @DisplayName("Explicit connection values are converted and reach the client")
    void testConnectionExplicitParams() throws Exception {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(
                                BedrockEmbeddingModelConnection.class.getName())
                        .addInitialArgument("region", "eu-west-1")
                        .addInitialArgument("embed_concurrency", "8")
                        .addInitialArgument("max_retries", 0L)
                        .build();
        BedrockEmbeddingModelConnection conn = new BedrockEmbeddingModelConnection(desc, NOOP);
        try {
            assertThat(conn.client().serviceClientConfiguration().region())
                    .isEqualTo(Region.EU_WEST_1);
            assertThat(((ThreadPoolExecutor) conn.embedPool()).getCorePoolSize()).isEqualTo(8);
            assertThat(maxAttempts(conn.client())).isOne();
        } finally {
            conn.close();
        }
    }

    static Stream<Arguments> invalidConnectionArguments() {
        return Stream.of(
                Arguments.of("embed_concurrency", 0),
                Arguments.of("embed_concurrency", -1),
                Arguments.of("max_retries", -1),
                Arguments.of("region", "  "),
                Arguments.of("region", 123),
                Arguments.of("embed_concurency", 8));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "standard", "legacy", "in-region"})
    @DisplayName("max_retries sets the attempts of the retry strategy the AWS SDK resolves")
    void testMaxRetriesKeepsResolvedRetryMode(String defaultsMode) throws Exception {
        String previous = System.getProperty("aws.defaultsMode");
        if (!defaultsMode.isEmpty()) {
            System.setProperty("aws.defaultsMode", defaultsMode);
        }
        BedrockEmbeddingModelConnection conn;
        BedrockRuntimeClient sdkDefault;
        try {
            conn =
                    new BedrockEmbeddingModelConnection(
                            new ResourceDescriptor(
                                    BedrockEmbeddingModelConnection.class.getName(),
                                    Map.of("region", "us-west-2", "max_retries", 5)),
                            NOOP);
            sdkDefault = BedrockRuntimeClient.builder().region(Region.US_WEST_2).build();
        } finally {
            if (previous == null) {
                System.clearProperty("aws.defaultsMode");
            } else {
                System.setProperty("aws.defaultsMode", previous);
            }
        }
        try {
            assertThat(maxAttempts(conn.client())).isEqualTo(6);
            assertThat(retryStrategy(conn.client()).getClass())
                    .isEqualTo(retryStrategy(sdkDefault).getClass());
        } finally {
            sdkDefault.close();
            conn.close();
        }
    }

    @ParameterizedTest
    @MethodSource("retryModes")
    @DisplayName("retry_mode selects the AWS SDK retry strategy, and max_retries still applies")
    void testRetryModeSelectsStrategy(
            String retryMode,
            Class<? extends RetryStrategy> strategyType,
            Integer maxRetries,
            int expectedAttempts)
            throws Exception {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("region", "us-west-2");
        arguments.put("retry_mode", retryMode);
        if (maxRetries != null) {
            arguments.put("max_retries", maxRetries);
        }
        BedrockEmbeddingModelConnection conn =
                new BedrockEmbeddingModelConnection(
                        new ResourceDescriptor(
                                BedrockEmbeddingModelConnection.class.getName(), arguments),
                        NOOP);
        try {
            assertThat(retryStrategy(conn.client())).isInstanceOf(strategyType);
            assertThat(maxAttempts(conn.client())).isEqualTo(expectedAttempts);
        } finally {
            conn.close();
        }
    }

    static Stream<Arguments> retryModes() {
        return Stream.of(
                Arguments.of("standard", StandardRetryStrategy.class, null, 3),
                Arguments.of("adaptive", AdaptiveRetryStrategy.class, null, 3),
                Arguments.of("legacy", LegacyRetryStrategy.class, null, 4),
                Arguments.of("standard", StandardRetryStrategy.class, 5, 6),
                Arguments.of("adaptive", AdaptiveRetryStrategy.class, 5, 6),
                Arguments.of("legacy", LegacyRetryStrategy.class, 5, 6));
    }

    @ParameterizedTest
    @ValueSource(strings = {"fast", "ADAPTIVE_V2", ""})
    @DisplayName("An unsupported retry_mode is rejected with its name")
    void testInvalidRetryModeRejected(String retryMode) {
        ResourceDescriptor desc =
                new ResourceDescriptor(
                        BedrockEmbeddingModelConnection.class.getName(),
                        Map.of("region", "us-west-2", "retry_mode", retryMode));

        assertThatThrownBy(() -> new BedrockEmbeddingModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("retry_mode:");
    }

    @Test
    @DisplayName("The largest max_retries does not overflow the SDK attempt count")
    void testMaxRetriesUpperBound() throws Exception {
        BedrockEmbeddingModelConnection conn =
                new BedrockEmbeddingModelConnection(
                        new ResourceDescriptor(
                                BedrockEmbeddingModelConnection.class.getName(),
                                Map.of("region", "us-west-2", "max_retries", Integer.MAX_VALUE)),
                        NOOP);
        try {
            assertThat(maxAttempts(conn.client())).isEqualTo(Integer.MAX_VALUE);
        } finally {
            conn.close();
        }
    }

    @Test
    @DisplayName("A model on the connection is rejected with a pointer to the setup")
    void testConnectionRejectsModelWithGuidance() {
        ResourceDescriptor desc =
                new ResourceDescriptor(
                        BedrockEmbeddingModelConnection.class.getName(),
                        Map.of("model", "amazon.titan-embed-text-v2:0"));

        assertThatThrownBy(() -> new BedrockEmbeddingModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "model: not a connection parameter; set it on BedrockEmbeddingModelSetup");
    }

    @Test
    @DisplayName("YAML-declared resources are converted and validated when created")
    void testYamlDeclaredResources(@TempDir Path dir) throws Exception {
        Path valid = dir.resolve("valid.yaml");
        Files.writeString(
                valid,
                String.join(
                        "\n",
                        "embedding_model_connections:",
                        "  - name: bedrock_conn",
                        "    clazz: bedrock",
                        "    type: java",
                        "    region: eu-west-1",
                        "    embed_concurrency: \"2\"",
                        "embedding_model_setups:",
                        "  - name: bedrock_embed",
                        "    clazz: bedrock",
                        "    type: java",
                        "    connection: bedrock_conn",
                        "    dimensions: 768",
                        "    model: ' '",
                        "    additional_kwargs:",
                        "      model: null",
                        "      dimensions: '512'",
                        ""));
        Map<ResourceType, Map<String, Object>> shared =
                YamlLoader.buildAgents(valid).getSharedResources();

        BedrockEmbeddingModelConnection conn =
                new BedrockEmbeddingModelConnection(
                        (ResourceDescriptor)
                                shared.get(ResourceType.EMBEDDING_MODEL_CONNECTION)
                                        .get("bedrock_conn"),
                        NOOP);
        try {
            assertThat(conn.client().serviceClientConfiguration().region())
                    .isEqualTo(Region.EU_WEST_1);
            assertThat(((ThreadPoolExecutor) conn.embedPool()).getCorePoolSize()).isEqualTo(2);
        } finally {
            conn.close();
        }
        BedrockEmbeddingModelSetup setup =
                new BedrockEmbeddingModelSetup(
                        (ResourceDescriptor)
                                shared.get(ResourceType.EMBEDDING_MODEL).get("bedrock_embed"),
                        NOOP);
        assertThat(setup.getParameters())
                .isEqualTo(Map.of("model", "amazon.titan-embed-text-v2:0", "dimensions", 512));

        Path typo = dir.resolve("typo.yaml");
        Files.writeString(
                typo,
                String.join(
                        "\n",
                        "embedding_model_setups:",
                        "  - name: bedrock_embed",
                        "    clazz: bedrock",
                        "    type: java",
                        "    connection: bedrock_conn",
                        "    dimension: 512",
                        ""));
        ResourceDescriptor typoDescriptor =
                (ResourceDescriptor)
                        YamlLoader.buildAgents(typo)
                                .getSharedResources()
                                .get(ResourceType.EMBEDDING_MODEL)
                                .get("bedrock_embed");
        assertThatThrownBy(() -> new BedrockEmbeddingModelSetup(typoDescriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown resource parameter: dimension");
    }

    @ParameterizedTest
    @MethodSource("invalidConnectionArguments")
    @DisplayName("Invalid or unknown connection parameters fail with the parameter name")
    void testConnectionRejectsInvalidParams(String key, Object value) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put(key, value);
        ResourceDescriptor desc =
                new ResourceDescriptor(BedrockEmbeddingModelConnection.class.getName(), arguments);

        assertThatThrownBy(() -> new BedrockEmbeddingModelConnection(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    @DisplayName("Setup converts dimensions and requires a connection")
    void testSetupDimensionsAndConnection() {
        BedrockEmbeddingModelSetup setup =
                new BedrockEmbeddingModelSetup(
                        new ResourceDescriptor(
                                BedrockEmbeddingModelSetup.class.getName(),
                                Map.of("connection", "conn", "dimensions", "512")),
                        NOOP);
        assertThat(setup.getParameters()).containsEntry("dimensions", 512);

        assertThatThrownBy(
                        () ->
                                new BedrockEmbeddingModelSetup(
                                        new ResourceDescriptor(
                                                BedrockEmbeddingModelSetup.class.getName(),
                                                Map.of()),
                                        NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connection");
    }

    static Stream<Arguments> invalidSetupArguments() {
        return Stream.of(
                Arguments.of("dimensions", 300),
                Arguments.of("dimensions", 0),
                Arguments.of("dimensions", 4294967808L),
                Arguments.of("connection", " "),
                Arguments.of("dimension", 256));
    }

    @ParameterizedTest
    @MethodSource("invalidSetupArguments")
    @DisplayName("Invalid or unknown setup parameters fail with the parameter name")
    void testSetupRejectsInvalidParams(String key, Object value) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("connection", "conn");
        arguments.put(key, value);
        ResourceDescriptor desc =
                new ResourceDescriptor(BedrockEmbeddingModelSetup.class.getName(), arguments);

        assertThatThrownBy(() -> new BedrockEmbeddingModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"normalize", "inputText", "embeddingTypes", "dimension"})
    void unsupportedOptionsAreRejectedAtSetupAndCallTime(String key) throws Exception {
        Map<String, Object> unsupported = Map.of(key, "ignored-before");
        var descriptor =
                new ResourceDescriptor(
                        BedrockEmbeddingModelSetup.class.getName(),
                        Map.of("connection", "conn", "additional_kwargs", unsupported));
        assertThatThrownBy(() -> new BedrockEmbeddingModelSetup(descriptor, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key)
                .hasMessageNotContaining("ignored-before");

        var connection = mock(BaseEmbeddingModelConnection.class);
        var setup =
                new BedrockEmbeddingModelSetup(
                        new ResourceDescriptor(
                                BedrockEmbeddingModelSetup.class.getName(),
                                Map.of("connection", "conn")),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        assertThatThrownBy(() -> setup.embed("query", unsupported))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
        verifyNoInteractions(connection);
    }

    @Test
    @DisplayName("The setup validates dimensions before dispatch and applies them to one call")
    void testSetupDimensionsReachRequest() throws Exception {
        BedrockRuntimeClient client = mock(BedrockRuntimeClient.class);
        when(client.invokeModel(any(InvokeModelRequest.class)))
                .thenReturn(
                        InvokeModelResponse.builder()
                                .body(SdkBytes.fromUtf8String("{\"embedding\":[0.1]}"))
                                .build());
        BedrockEmbeddingModelConnection conn =
                new BedrockEmbeddingModelConnection(
                        connDescriptor(null), NOOP, client, Executors.newFixedThreadPool(1));
        try {
            BedrockEmbeddingModelSetup setup =
                    new BedrockEmbeddingModelSetup(
                            new ResourceDescriptor(
                                    BedrockEmbeddingModelSetup.class.getName(),
                                    Map.of(
                                            "connection",
                                            "conn",
                                            "dimensions",
                                            1024,
                                            "additional_kwargs",
                                            Map.of("dimensions", 256))),
                            TestResourceContexts.fromGetResource((a, b) -> conn));
            setup.open();
            assertThatThrownBy(() -> setup.embed("invalid", Map.of("dimensions", 768)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("dimensions");
            assertThatThrownBy(() -> setup.embed(List.of(), Map.of("additional_kwargs", Map.of())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("additional_kwargs");
            assertThatThrownBy(
                            () ->
                                    conn.embed(
                                            "invalid",
                                            Map.of("model", setup.getModel(), "dimensions", 512.5)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("dimensions");
            verifyNoInteractions(client);
            setup.embed("query", Map.of("dimensions", 512L));
            setup.embed("clear", Collections.singletonMap("dimensions", null));
            setup.embed("text");
            conn.embed("direct", Map.of("model", setup.getModel(), "dimensions", 1024L));

            ArgumentCaptor<InvokeModelRequest> request =
                    ArgumentCaptor.forClass(InvokeModelRequest.class);
            verify(client, times(4)).invokeModel(request.capture());
            List<InvokeModelRequest> requests = request.getAllValues();
            ObjectMapper mapper = new ObjectMapper();
            assertThat(mapper.readTree(requests.get(0).body().asUtf8String()))
                    .isEqualTo(
                            mapper.readTree(
                                    "{\"inputText\":\"query\",\"normalize\":true,\"dimensions\":512}"));
            assertThat(mapper.readTree(requests.get(1).body().asUtf8String()).has("dimensions"))
                    .isFalse();
            assertThat(
                            mapper.readTree(requests.get(2).body().asUtf8String())
                                    .get("dimensions")
                                    .intValue())
                    .isEqualTo(256);
            assertThat(
                            mapper.readTree(requests.get(3).body().asUtf8String())
                                    .get("dimensions")
                                    .intValue())
                    .isEqualTo(1024);
        } finally {
            conn.close();
        }
    }

    @Test
    @DisplayName("Setup getParameters includes model and dimensions")
    void testSetupParameters() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockEmbeddingModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", "amazon.titan-embed-text-v2:0")
                        .addInitialArgument("dimensions", 1024)
                        .build();
        BedrockEmbeddingModelSetup setup = new BedrockEmbeddingModelSetup(desc, NOOP);

        Map<String, Object> params = setup.getParameters();
        assertThat(params).containsEntry("model", "amazon.titan-embed-text-v2:0");
        assertThat(params).containsEntry("dimensions", 1024);
        assertThat(setup).isInstanceOf(BaseEmbeddingModelSetup.class);
    }

    @Test
    @DisplayName("Setup getParameters omits null dimensions")
    void testSetupParametersNoDimensions() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockEmbeddingModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", "amazon.titan-embed-text-v2:0")
                        .build();
        BedrockEmbeddingModelSetup setup = new BedrockEmbeddingModelSetup(desc, NOOP);

        assertThat(setup.getParameters()).doesNotContainKey("dimensions");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Setup rejects a blank model instead of sending it as the model ID")
    void testSetupBlankModelRejected(String model) {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockEmbeddingModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", model)
                        .build();

        assertThatThrownBy(() -> new BedrockEmbeddingModelSetup(desc, NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model: value must not be blank");
    }

    @Test
    @DisplayName("Setup converts a numeric model ID to a string")
    void testSetupConvertsModelId() {
        ResourceDescriptor desc =
                ResourceDescriptor.Builder.newBuilder(BedrockEmbeddingModelSetup.class.getName())
                        .addInitialArgument("connection", "conn")
                        .addInitialArgument("model", 123)
                        .build();

        BedrockEmbeddingModelSetup setup = new BedrockEmbeddingModelSetup(desc, NOOP);
        assertThat(setup.getModel()).isEqualTo("123");
        assertThat(setup.getParameters()).containsEntry("model", "123");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("An omitted or null model is resolved by the setup")
    void testSetupDefaultModel(boolean explicitNull) {
        ResourceDescriptor.Builder builder =
                ResourceDescriptor.Builder.newBuilder(BedrockEmbeddingModelSetup.class.getName())
                        .addInitialArgument("connection", "conn");
        if (explicitNull) {
            builder.addInitialArgument("model", null);
        }
        BedrockEmbeddingModelSetup setup = new BedrockEmbeddingModelSetup(builder.build(), NOOP);
        assertThat(setup.getModel()).isEqualTo("amazon.titan-embed-text-v2:0");
        assertThat(setup.getParameters()).containsEntry("model", setup.getModel());
    }

    @Test
    @DisplayName("Batch embedding aggregates token usage from worker results")
    void testBatchEmbeddingAggregatesTokenUsage() throws Exception {
        BedrockRuntimeClient client = mock(BedrockRuntimeClient.class);
        when(client.invokeModel(any(InvokeModelRequest.class)))
                .thenReturn(
                        InvokeModelResponse.builder()
                                .body(
                                        SdkBytes.fromUtf8String(
                                                "{\"embedding\":[0.1,0.2],\"inputTextTokenCount\":5}"))
                                .build());

        ExecutorService embedPool = Executors.newFixedThreadPool(2);
        BedrockEmbeddingModelConnection conn =
                new BedrockEmbeddingModelConnection(connDescriptor(null), NOOP, client, embedPool);

        try {
            EmbeddingResult<List<float[]>> result =
                    conn.embed(
                            List.of(new TextBlock("first"), new TextBlock("second")),
                            Map.of("model", "mock-model"));

            assertThat(result.getEmbeddings()).hasSize(2);
            assertThat(result.getEmbeddings().get(0)).containsExactly(0.1f, 0.2f);
            assertThat(result.getEmbeddings().get(1)).containsExactly(0.1f, 0.2f);
            assertThat(result.getTokenUsage()).isNotNull();
            assertThat(result.getTokenUsage().getPromptTokens()).isEqualTo(10L);
            assertThat(result.getTokenUsage().getTotalTokens()).isEqualTo(10L);
            verify(client, times(2)).invokeModel(any(InvokeModelRequest.class));
        } finally {
            conn.close();
        }
    }

    @Test
    void testRejectsEntireBatchBeforeStartingRequests() throws Exception {
        BedrockRuntimeClient client = mock(BedrockRuntimeClient.class);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        BedrockEmbeddingModelConnection conn =
                new BedrockEmbeddingModelConnection(connDescriptor(null), NOOP, client, pool);
        try {
            ImageBlock image = ImageBlock.fromBase64("image/png", "aGk=");
            org.junit.jupiter.api.Assertions.assertThrows(
                    UnsupportedContentBlockException.class, () -> conn.embed(image, Map.of()));
            org.junit.jupiter.api.Assertions.assertThrows(
                    UnsupportedContentBlockException.class,
                    () -> conn.embed(List.of(new TextBlock("first"), image), Map.of()));
            org.mockito.Mockito.verifyNoInteractions(client);
        } finally {
            conn.close();
        }
    }

    @Test
    void testSetupModelAndPerCallOverrideReachRequest() throws Exception {
        BedrockRuntimeClient client = mock(BedrockRuntimeClient.class);
        when(client.invokeModel(any(InvokeModelRequest.class)))
                .thenReturn(
                        InvokeModelResponse.builder()
                                .body(SdkBytes.fromUtf8String("{\"embedding\":[0.1]}"))
                                .build());
        BedrockEmbeddingModelConnection conn =
                new BedrockEmbeddingModelConnection(
                        connDescriptor(null), NOOP, client, Executors.newFixedThreadPool(1));
        try {
            ResourceContext context = TestResourceContexts.fromGetResource((a, b) -> conn);
            for (Map<String, Object> arguments :
                    List.of(
                            Map.<String, Object>of("connection", "conn"),
                            Map.<String, Object>of(
                                    "connection", "conn", "model", " custom-model "))) {
                BedrockEmbeddingModelSetup setup =
                        new BedrockEmbeddingModelSetup(
                                new ResourceDescriptor(
                                        BedrockEmbeddingModelSetup.class.getName(), arguments),
                                context);
                setup.open();
                setup.embed("first");
                setup.embed("second", Map.of("model", "override-model"));
                setup.embed("third", Map.of("model", 456L));
            }
            ArgumentCaptor<InvokeModelRequest> requests =
                    ArgumentCaptor.forClass(InvokeModelRequest.class);
            verify(client, times(6)).invokeModel(requests.capture());
            assertThat(requests.getAllValues())
                    .extracting(InvokeModelRequest::modelId)
                    .containsExactly(
                            "amazon.titan-embed-text-v2:0",
                            "override-model",
                            "456",
                            " custom-model ",
                            "override-model",
                            "456");
        } finally {
            conn.close();
        }
    }

    @Test
    void testInvalidCallModelsFailBeforeAnyRequest() throws Exception {
        BedrockRuntimeClient client = mock(BedrockRuntimeClient.class);
        BedrockEmbeddingModelConnection conn =
                new BedrockEmbeddingModelConnection(
                        connDescriptor(null), NOOP, client, Executors.newFixedThreadPool(1));
        try {
            BedrockEmbeddingModelSetup setup =
                    new BedrockEmbeddingModelSetup(
                            new ResourceDescriptor(
                                    BedrockEmbeddingModelSetup.class.getName(),
                                    Map.of("connection", "conn")),
                            TestResourceContexts.fromGetResource((a, b) -> conn));
            setup.open();
            for (Object model : new Object[] {null, "", "   "}) {
                Map<String, Object> params = new HashMap<>();
                params.put("model", model);
                assertThatThrownBy(
                                () ->
                                        conn.embed(
                                                List.of(new TextBlock("one"), new TextBlock("two")),
                                                params))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("non-empty 'model'");
                assertThatThrownBy(() -> setup.embed("one", params))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("model");
            }
            assertThatThrownBy(() -> conn.embed("one", Map.of("model", 42)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("non-empty 'model'");
            assertThatThrownBy(() -> conn.embed("one", Map.of()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("non-empty 'model'");
            verifyNoInteractions(client);
        } finally {
            conn.close();
        }
    }
}
