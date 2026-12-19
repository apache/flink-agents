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

package org.apache.flink.agents.integrations.chatmodels.bedrock;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.agents.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.AdaptiveRetryStrategy;
import software.amazon.awssdk.retries.LegacyRetryStrategy;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.retries.api.RetryStrategy;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.OutputFormatType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Tests for {@link BedrockChatModelConnection}. */
class BedrockChatModelConnectionTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static final BedrockChatModelConnection CONNECTION =
            new BedrockChatModelConnection(descriptor(Map.of("region", "us-east-1")), NOOP);

    private static ResourceDescriptor descriptor(Map<String, Object> arguments) {
        return new ResourceDescriptor(ResourceName.ChatModel.BEDROCK_CONNECTION, arguments);
    }

    private static BedrockChatModelConnection connection() {
        return CONNECTION;
    }

    @AfterAll
    static void closeConnection() throws Exception {
        connection().close();
    }

    static Stream<Arguments> invalidConnectionArguments() {
        return Stream.of(
                Arguments.of("region", "  "),
                Arguments.of("region", 123),
                Arguments.of("max_retries", -1),
                Arguments.of("max_retries", 0.5),
                Arguments.of("retry_mode", "fast"),
                Arguments.of("max_retry", 2),
                Arguments.of("model", "test-model"));
    }

    @ParameterizedTest
    @MethodSource("invalidConnectionArguments")
    void rejectsInvalidConnectionArguments(String key, Object value) {
        assertThatThrownBy(
                        () -> new BedrockChatModelConnection(descriptor(Map.of(key, value)), NOOP))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    @Test
    void validationErrorsNeverEchoValuesOrCauses() {
        String secret = "{{SECRET_2vn8r4xz}}";
        for (Map.Entry<String, Object> invalid :
                List.<Map.Entry<String, Object>>of(
                        Map.entry("retry_mode", secret),
                        Map.entry("max_retries", secret),
                        Map.entry("region", List.of(secret)),
                        Map.entry("retry_modee", secret))) {
            Throwable error =
                    catchThrowable(
                            () ->
                                    new BedrockChatModelConnection(
                                            descriptor(
                                                    Map.of(invalid.getKey(), invalid.getValue())),
                                            NOOP));
            assertThat(error)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(invalid.getKey())
                    .hasMessageNotContaining(secret);
            Throwable cause = error.getCause();
            while (cause != null) {
                assertThat(cause.getMessage()).doesNotContain(secret);
                cause = cause.getCause();
            }
        }
    }

    /** Minimal tool carrying only metadata; never invoked in these tests. */
    private static final class SchemaOnlyTool extends Tool {
        SchemaOnlyTool(String inputSchema) {
            super(new ToolMetadata("add", "Add two numbers.", inputSchema));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            throw new UnsupportedOperationException("not invoked in this test");
        }
    }

    private static ChatMessage toolMessage(String externalId, String content) {
        return ChatMessage.tool(
                new ToolResultBlock(externalId, List.of(new TextBlock(content)), false));
    }

    private static RetryStrategy retries(BedrockRuntimeClient client) {
        return client.serviceClientConfiguration()
                .overrideConfiguration()
                .retryStrategy()
                .orElseThrow();
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void omittedRegionAndRetriesUseSdkDefaults() {
        String previous = System.setProperty("aws.region", "ap-south-1");
        try (BedrockRuntimeClient sdk = BedrockRuntimeClient.create();
                BedrockRuntimeClient client =
                        BedrockChatModelConnection.createClient(descriptor(Map.of()))) {
            assertThat(client.serviceClientConfiguration().region()).isEqualTo(Region.AP_SOUTH_1);
            assertThat(retries(client).maxAttempts()).isEqualTo(retries(sdk).maxAttempts());
            assertThat(retries(client)).isExactlyInstanceOf(retries(sdk).getClass());
        } finally {
            restoreProperty("aws.region", previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"standard", "legacy", "in-region"})
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void maxRetriesPreservesSdkMode(String defaultsMode) {
        String previous = System.setProperty("aws.defaultsMode", defaultsMode);
        ResourceDescriptor descriptor =
                descriptor(Map.of("region", "us-west-2", "max_retries", 0L));
        try (BedrockRuntimeClient sdk =
                        BedrockRuntimeClient.builder().region(Region.US_WEST_2).build();
                BedrockRuntimeClient client = BedrockChatModelConnection.createClient(descriptor)) {
            assertThat(client.serviceClientConfiguration().region()).isEqualTo(Region.US_WEST_2);
            assertThat(retries(client)).isExactlyInstanceOf(retries(sdk).getClass());
            assertThat(retries(client).maxAttempts()).isOne();
        } finally {
            restoreProperty("aws.defaultsMode", previous);
        }
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    @Test
    void retryModeAloneKeepsSdkAttemptLimit() {
        ResourceDescriptor descriptor =
                descriptor(Map.of("region", "us-west-2", "retry_mode", "standard"));
        try (BedrockRuntimeClient sdk =
                        BedrockRuntimeClient.builder()
                                .region(Region.US_WEST_2)
                                .overrideConfiguration(
                                        config -> config.retryStrategy(RetryMode.STANDARD))
                                .build();
                BedrockRuntimeClient client = BedrockChatModelConnection.createClient(descriptor)) {
            assertThat(retries(client)).isInstanceOf(StandardRetryStrategy.class);
            assertThat(retries(client).maxAttempts()).isEqualTo(retries(sdk).maxAttempts());
        }
    }

    static Stream<Arguments> retryModes() {
        return Stream.of(
                Arguments.of("standard", StandardRetryStrategy.class, 2, 3),
                Arguments.of("adaptive", AdaptiveRetryStrategy.class, 5, 6),
                Arguments.of(
                        "legacy", LegacyRetryStrategy.class, Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @ParameterizedTest
    @MethodSource("retryModes")
    void retryModeAndAttemptLimitReachClient(
            String mode, Class<? extends RetryStrategy> type, int maxRetries, int attempts) {
        ResourceDescriptor descriptor =
                descriptor(
                        Map.of(
                                "region",
                                "us-east-1",
                                "retry_mode",
                                mode,
                                "max_retries",
                                maxRetries));
        try (BedrockRuntimeClient client = BedrockChatModelConnection.createClient(descriptor)) {
            assertThat(retries(client)).isInstanceOf(type);
            assertThat(retries(client).maxAttempts()).isEqualTo(attempts);
        }
    }

    @Test
    void testChatThrowsWithoutModel() {
        assertThatThrownBy(
                        () -> connection().chat(List.of(ChatMessage.user("hello")), null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
    }

    @Test
    void queryEvaluatesRequestModel() {
        assertThat(support(connection(), Map.of()))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(supportFor("   ")).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(supportFor(INCAPABLE_MODEL)).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(supportFor(CAPABLE_MODEL))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    private static NativeStructuredOutputSupport support(
            BedrockChatModelConnection connection, Map<String, Object> modelParams) {
        return connection.supportsNativeStructuredOutput(Profile.class, null, modelParams);
    }

    /** The query's answer for the request model. */
    private static NativeStructuredOutputSupport supportFor(String model) {
        // Without a default, a null or blank model reaches the capability check unresolved.
        return support(connection(), params(model));
    }

    @Test
    @DisplayName("chat accepts a POJO output schema instead of rejecting it as untranslatable")
    void testChatAcceptsPojoOutputSchema() {
        // A connection that does not translate schemas itself inherits a four-argument chat that
        // refuses every non-null schema outright, so the feature can be removed at the call
        // boundary while buildRequest still wires outputConfig correctly. Configuring no model
        // makes the overridden path fail while resolving the model, which reports that the schema
        // was accepted and a request was being built, without any call reaching the provider.
        List<ChatMessage> msgs = List.of(new ChatMessage(MessageRole.USER, "hello"));
        assertThatThrownBy(
                        () -> connection().chat(msgs, null, Collections.emptyMap(), Profile.class))
                .isNotInstanceOf(UnsupportedOperationException.class)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("stripMarkdownFences: normal text with braces is not modified")
    void testStripMarkdownFencesPreservesTextWithBraces() {
        assertThat(BedrockChatUtils.stripMarkdownFences("Use the format {key: value} for config"))
                .isEqualTo("Use the format {key: value} for config");
    }

    @Test
    @DisplayName("stripMarkdownFences: clean JSON passes through")
    void testStripMarkdownFencesCleanJson() {
        assertThat(BedrockChatUtils.stripMarkdownFences("{\"score\": 5, \"reasons\": []}"))
                .isEqualTo("{\"score\": 5, \"reasons\": []}");
    }

    @Test
    @DisplayName("stripMarkdownFences: strips ```json fences")
    void testStripMarkdownFencesJsonBlock() {
        assertThat(BedrockChatUtils.stripMarkdownFences("```json\n{\"score\": 5}\n```"))
                .isEqualTo("{\"score\": 5}");
    }

    @Test
    @DisplayName("stripMarkdownFences: strips plain ``` fences")
    void testStripMarkdownFencesPlainBlock() {
        assertThat(BedrockChatUtils.stripMarkdownFences("```\n{\"id\": \"P001\"}\n```"))
                .isEqualTo("{\"id\": \"P001\"}");
    }

    @Test
    @DisplayName("stripMarkdownFences: null returns null")
    void testStripMarkdownFencesNull() {
        assertThat(BedrockChatUtils.stripMarkdownFences(null)).isNull();
    }

    @Test
    @DisplayName("buildRequest: the effective model id lands in the request")
    void testBuildRequestResolvesModelId() {
        List<ChatMessage> messages = List.of(ChatMessage.user("hello"));

        assertThatThrownBy(() -> connection().buildRequest(messages, null, Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");

        ConverseRequest fromCall =
                connection().buildRequest(messages, null, Map.of("model", "per-call-model"), null);
        assertThat(fromCall.modelId()).isEqualTo("per-call-model");
    }

    @Test
    @DisplayName("buildRequest: tools land in toolConfig")
    void testBuildRequestPreservesToolConfig() {
        ConverseRequest request =
                connection()
                        .buildRequest(
                                List.of(ChatMessage.user("hello")),
                                List.of(new SchemaOnlyTool("{\"type\": \"object\"}")),
                                Map.of("model", INCAPABLE_MODEL),
                                null);

        assertThat(request.toolConfig()).isNotNull();
        assertThat(request.toolConfig().tools()).hasSize(1);
        assertThat(request.toolConfig().tools().get(0).toolSpec().name()).isEqualTo("add");
        assertThat(request.toolConfig().tools().get(0).toolSpec().description())
                .isEqualTo("Add two numbers.");
        assertThat(request.toolConfig().tools().get(0).toolSpec().inputSchema().json().asMap())
                .containsEntry("type", Document.fromString("object"));
    }

    @Test
    @DisplayName("buildRequest: system messages land in system, the rest in messages")
    void testBuildRequestPreservesSystemMessages() {
        ConverseRequest request =
                connection()
                        .buildRequest(
                                List.of(ChatMessage.system("be terse"), ChatMessage.user("hello")),
                                null,
                                Map.of("model", INCAPABLE_MODEL),
                                null);

        assertThat(request.system()).hasSize(1);
        assertThat(request.system().get(0).text()).isEqualTo("be terse");
        assertThat(request.messages()).hasSize(1);
        assertThat(request.messages().get(0).role()).isEqualTo(ConversationRole.USER);
        assertThat(request.messages().get(0).content().get(0).text()).isEqualTo("hello");
    }

    @Test
    @DisplayName("buildRequest: temperature and max_tokens land in inferenceConfig")
    void testBuildRequestPreservesInferenceConfig() {
        List<ChatMessage> messages = List.of(ChatMessage.user("hello"));

        ConverseRequest configured =
                connection()
                        .buildRequest(
                                messages,
                                null,
                                Map.of(
                                        "model",
                                        INCAPABLE_MODEL,
                                        "temperature",
                                        0.7,
                                        "max_tokens",
                                        64),
                                null);
        assertThat(configured.inferenceConfig()).isNotNull();
        assertThat(configured.inferenceConfig().temperature()).isEqualTo(0.7f);
        assertThat(configured.inferenceConfig().maxTokens()).isEqualTo(64);

        ConverseRequest bare =
                connection().buildRequest(messages, null, Map.of("model", INCAPABLE_MODEL), null);
        assertThat(bare.inferenceConfig()).isNull();
    }

    @Test
    @DisplayName("buildRequest: consecutive tool messages merge into one user message")
    void testBuildRequestMergesConsecutiveToolMessages() {
        ConverseRequest request =
                connection()
                        .buildRequest(
                                List.of(
                                        ChatMessage.user("hello"),
                                        toolMessage("call-1", "first result"),
                                        toolMessage("call-2", "second result")),
                                null,
                                Map.of("model", INCAPABLE_MODEL),
                                null);

        assertThat(request.messages()).hasSize(2);
        Message merged = request.messages().get(1);
        assertThat(merged.role()).isEqualTo(ConversationRole.USER);
        assertThat(merged.content()).hasSize(2);
        assertThat(merged.content())
                .extracting(block -> block.toolResult().toolUseId())
                .containsExactly("call-1", "call-2");
    }

    /** Documented on its AWS model card as supporting structured output. */
    private static final String CAPABLE_MODEL = "anthropic.claude-sonnet-4-5-20250929-v1:0";

    /** Documented on its AWS model card as not supporting structured output. */
    private static final String INCAPABLE_MODEL = "amazon.nova-micro-v1:0";

    private static final ObjectMapper SCHEMA_MAPPER = new ObjectMapper();

    /** Output schema fixture for tests that need a POJO class schema of any shape. */
    public static class Profile {
        public String name;
    }

    /** Output schema fixture with a map field whose values carry a type. */
    public static class Reading {
        public Map<String, Integer> counts;
    }

    /** Output schema fixture whose fields are declared in an order other than alphabetical. */
    public static class Task {
        public String title;

        public int priority;

        public boolean archived;
    }

    /**
     * Output schema fixture whose enum constants are deserialized from values other than their
     * names, one through {@code @JsonProperty} on the constants and one through a
     * {@code @JsonValue} method.
     */
    public static class Ticket {
        public Status status;

        public Phase phase;
    }

    public enum Status {
        @JsonProperty("in-progress")
        IN_PROGRESS,
        @JsonProperty("done")
        DONE
    }

    public enum Phase {
        STARTED("started"),
        FINISHED("finished");

        private final String wire;

        Phase(String wire) {
            this.wire = wire;
        }

        @JsonValue
        public String wire() {
            return wire;
        }
    }

    /**
     * Every model id the connection reports capable.
     *
     * <p>The list is the whole allowlist, so an entry dropped or mistyped fails here rather than
     * narrowing capability silently. The differing suffix shapes are part of what is under test:
     * {@code mistral.mistral-large-3-675b-instruct} carries no version suffix, {@code
     * openai.gpt-oss-120b-1:0} carries {@code -1:0}, {@code
     * anthropic.claude-sonnet-4-5-20250929-v1:0} carries {@code -v1:0}, and {@code
     * anthropic.claude-opus-4-6-v1} carries {@code -v1} with no {@code :0}, so a rule that assumes
     * one shape fails on the others.
     */
    private static Stream<String> capableModels() {
        return Stream.of(
                "anthropic.claude-sonnet-4-5-20250929-v1:0",
                "anthropic.claude-opus-4-5-20251101-v1:0",
                "anthropic.claude-haiku-4-5-20251001-v1:0",
                "anthropic.claude-opus-4-6-v1",
                "anthropic.claude-sonnet-4-6",
                "deepseek.v3-v1:0",
                "deepseek.v3.2",
                "google.gemma-3-12b-it",
                "google.gemma-3-27b-it",
                "minimax.minimax-m2",
                "minimax.minimax-m2.1",
                "minimax.minimax-m2.5",
                "mistral.mistral-large-3-675b-instruct",
                "mistral.devstral-2-123b",
                "mistral.magistral-small-2509",
                "mistral.ministral-3-14b-instruct",
                "mistral.ministral-3-3b-instruct",
                "mistral.ministral-3-8b-instruct",
                "mistral.voxtral-mini-3b-2507",
                "mistral.voxtral-small-24b-2507",
                "moonshot.kimi-k2-thinking",
                "moonshotai.kimi-k2.5",
                "nvidia.nemotron-nano-12b-v2",
                "nvidia.nemotron-nano-3-30b",
                "nvidia.nemotron-nano-9b-v2",
                "nvidia.nemotron-super-3-120b",
                "openai.gpt-oss-120b-1:0",
                "openai.gpt-oss-20b-1:0",
                "openai.gpt-5.6-luna",
                "openai.gpt-oss-safeguard-120b",
                "openai.gpt-oss-safeguard-20b",
                "qwen.qwen3-235b-a22b-2507-v1:0",
                "qwen.qwen3-32b-v1:0",
                "qwen.qwen3-coder-30b-a3b-v1:0",
                "qwen.qwen3-coder-480b-a35b-v1:0",
                "qwen.qwen3-coder-next",
                "qwen.qwen3-next-80b-a3b",
                "writer.palmyra-vision-7b",
                "zai.glm-4.7",
                "zai.glm-4.7-flash",
                "zai.glm-5");
    }

    private static Map<String, Object> params(String model) {
        Map<String, Object> params = new HashMap<>();
        params.put("model", model);
        return params;
    }

    /**
     * Reads the schema the request carries.
     *
     * <p>Walks the typed accessors because {@code ConverseRequest.toString()} prints the structure
     * as redacted sensitive data.
     */
    private static JsonNode nativeSchema(ConverseRequest request) throws Exception {
        return SCHEMA_MAPPER.readTree(
                request.outputConfig().textFormat().structure().jsonSchema().schema());
    }

    @ParameterizedTest
    @MethodSource("capableModels")
    @DisplayName("every documented model is recommended native")
    void testCapableModelsAreRecommendedNative(String model) {
        // Each listed request model is recommended for native structured output.
        assertThat(support(connection(), params(model)))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"us.", "eu.", "apac.", "au.", "jp.", "global."})
    @DisplayName("a geographic inference-profile prefix resolves to the model it fronts")
    void testGeoPrefixResolvesToTheModelItFronts(String prefix) {
        // A cross-Region inference profile id is a model id behind a leading segment, and the model
        // behind it is the one whose capability the request gets.
        String profile = prefix + "anthropic.claude-opus-4-6-v1";
        assertThat(supportFor(profile)).isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @Test
    @DisplayName("the us-gov inference-profile prefix resolves to the model it fronts")
    void testHyphenatedPrefixResolvesToTheModelItFronts() {
        // us-gov. is a documented prefix that no other documented prefix resembles, so a rule
        // written as a fixed set of prefixes tends to omit it while a leading-segment strip covers
        // it without being told.
        assertThat(supportFor("us-gov.openai.gpt-oss-120b-1:0"))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
    }

    @Test
    @DisplayName("a model documented as unsupported is feasible but not recommended")
    void testDocumentedUnsupportedModelReportsNotCapable() {
        // AWS documents this model as not supporting structured output, and it extends the
        // qwen.qwen3- prefix that several capable entries share. Any prefix match claims a
        // capability the provider denies.
        assertThat(supportFor("qwen.qwen3-vl-235b-a22b"))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                INCAPABLE_MODEL,
                "anthropic.claude-sonnet-4-20250514-v1:0",
                "mistral.mistral-large-2402-v1:0",
                "us.anthropic.claude-sonnet-4-20250514-v1:0"
            })
    @DisplayName("a model with no documented answer is feasible but not recommended")
    void testUndocumentedModelsReportNotCapable(String model) {
        // An absent answer is not a positive one. The middle two each extend a capable entry
        // truncated at a version boundary; the last is the id this module's own example uses, so
        // its behavior is pinned here rather than discovered at the provider.
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "arn:aws:bedrock:us-east-1::foundation-model/anthropic.claude-sonnet-4-5-20250929-v1:0",
                "arn:aws:bedrock:us-east-1:123456789012:application-inference-profile/anthropic.claude-sonnet-4-5-20250929-v1:0"
            })
    @DisplayName("an ARN is not recommended even when it spells out a capable model")
    void testArnFormsReportNotCapable(String model) {
        // An ARN names a resource rather than a model, and an application inference profile's
        // trailing segment can spell an id it does not front. A substring match reports both of
        // these capable.
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    @DisplayName("a null or blank model is feasible but not recommended")
    void testNullOrBlankModelReportsNotCapable(String model) {
        // The guard is load-bearing rather than defensive: the allowlist is an immutable Set, whose
        // contains(null) throws instead of reporting absence.
        assertThat(supportFor(model)).isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
    }

    @Test
    @DisplayName("the derived schema lists properties in the order the class declares them")
    void testDerivedSchemaKeepsDeclarationOrder() throws Exception {
        ConverseRequest request =
                connection()
                        .buildRequest(
                                List.of(ChatMessage.user("hello")),
                                null,
                                params(CAPABLE_MODEL),
                                Task.class);

        assertThat(nativeSchema(request).path("properties").fieldNames())
                .toIterable()
                .containsExactly("title", "priority", "archived");
    }

    @Test
    @DisplayName("the derived schema lists enum constants the way Jackson deserializes them")
    void testDerivedSchemaFollowsJacksonEnumValues() throws Exception {
        ConverseRequest request =
                connection()
                        .buildRequest(
                                List.of(ChatMessage.user("hello")),
                                null,
                                params(CAPABLE_MODEL),
                                Ticket.class);
        JsonNode properties = nativeSchema(request).path("properties");

        // Every listed value is one the model may emit, so each has to deserialize into the enum.
        // Listed by constant name instead, the mapper refuses every value the schema allows.
        List<Status> statuses = new ArrayList<>();
        for (JsonNode value : properties.path("status").path("enum")) {
            statuses.add(SCHEMA_MAPPER.treeToValue(value, Status.class));
        }
        assertThat(statuses).containsExactlyInAnyOrder(Status.values());

        List<Phase> phases = new ArrayList<>();
        for (JsonNode value : properties.path("phase").path("enum")) {
            phases.add(SCHEMA_MAPPER.treeToValue(value, Phase.class));
        }
        assertThat(phases).containsExactlyInAnyOrder(Phase.values());
    }

    @Test
    @DisplayName("the derived schema leaves map values untyped")
    void testDerivedSchemaLeavesMapsBare() throws Exception {
        ConverseRequest request =
                connection()
                        .buildRequest(
                                List.of(ChatMessage.user("hello")),
                                null,
                                params(CAPABLE_MODEL),
                                Reading.class);
        JsonNode schema = nativeSchema(request);

        // A map derives as a bare object. Typing its values renders them under
        // additionalProperties, which Bedrock accepts only as false and rejects as a subschema, so
        // the value type is left off rather than putting the request outside the accepted subset.
        assertThat(schema.path("properties").path("counts").path("type").asText())
                .isEqualTo("object");
        assertThat(schema.findValues("additionalProperties")).isEmpty();
    }

    @Test
    @DisplayName("tool definitions and an output schema ride the same request")
    void testToolConfigAndOutputConfigCoexist() {
        ConverseRequest request =
                connection()
                        .buildRequest(
                                List.of(ChatMessage.user("hello")),
                                List.of(new SchemaOnlyTool("{\"type\": \"object\"}")),
                                params(CAPABLE_MODEL),
                                Profile.class);

        // Converse carries tool definitions and an output schema together, so neither branch may
        // suppress the other.
        assertThat(request.toolConfig()).isNotNull();
        assertThat(request.toolConfig().tools()).hasSize(1);
        assertThat(request.outputConfig()).isNotNull();
        assertThat(request.outputConfig().textFormat().type())
                .isEqualTo(OutputFormatType.JSON_SCHEMA);
    }

    @Test
    @DisplayName("the native path applies for a POJO class schema")
    void testNativeSchemaAppliedWhenGateHolds() throws Exception {
        ConverseRequest applied =
                connection()
                        .buildRequest(
                                List.of(ChatMessage.user("hello")),
                                null,
                                params(CAPABLE_MODEL),
                                Profile.class);

        assertThat(applied.outputConfig().textFormat().type())
                .isEqualTo(OutputFormatType.JSON_SCHEMA);
        // Bedrock takes the schema as serialized text rather than as a typed object, so what
        // arrives has to parse back into the schema document itself.
        assertThat(nativeSchema(applied).path("type").asText()).isEqualTo("object");
    }

    private static Stream<Arguments> gateFailures() {
        return Stream.of(
                Arguments.of(CAPABLE_MODEL, null),
                // A RowTypeInfo schema arrives wrapped rather than as a bare Class and has no
                // native translation here, so it degrades to the fallback rather than failing.
                // Any non-Class object exercises the same gate as a RowTypeInfo schema.
                Arguments.of(CAPABLE_MODEL, "row<name STRING>"));
    }

    @ParameterizedTest
    @MethodSource("gateFailures")
    @DisplayName("the native path is skipped without a schema or for a non-POJO schema")
    void testNativeSchemaSkippedWhenGateFails(String model, Object outputSchema) {
        assertThat(
                        connection()
                                .buildRequest(
                                        List.of(ChatMessage.user("hello")),
                                        null,
                                        params(model),
                                        outputSchema)
                                .outputConfig())
                .isNull();
    }

    /** The exact answer a request's feasibility and its effective model's capability imply. */
    private static NativeStructuredOutputSupport expectedSupport(
            boolean feasible, boolean capable) {
        if (!feasible) {
            return NativeStructuredOutputSupport.INFEASIBLE;
        }
        return capable
                ? NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                : NativeStructuredOutputSupport.FEASIBLE;
    }

    @Test
    @DisplayName("the query is infeasible exactly when the native branch is skipped")
    void testQueryAgreesWithTheNativeBranch() {
        // Comparing the answer against what the request ends up carrying, rather than against a
        // literal, is what keeps the query and the branch from drifting in step. The schema,
        // tools and request model vary across the cases.
        BedrockChatModelConnection connection = connection();
        for (Object schema : Arrays.asList(Profile.class, "row<name STRING>", null)) {
            for (List<Tool> tools :
                    Arrays.asList(
                            List.<Tool>of(),
                            List.<Tool>of(new SchemaOnlyTool("{\"type\":\"object\"}")),
                            null)) {
                for (String model : Arrays.asList(CAPABLE_MODEL, INCAPABLE_MODEL)) {
                    Map<String, Object> modelParams = params(model);
                    NativeStructuredOutputSupport answer =
                            connection.supportsNativeStructuredOutput(schema, tools, modelParams);

                    ConverseRequest request =
                            connection.buildRequest(
                                    List.of(ChatMessage.user("hello")), tools, modelParams, schema);

                    NativeStructuredOutputSupport expected =
                            expectedSupport(schema == Profile.class, model.equals(CAPABLE_MODEL));
                    String label =
                            String.format("schema %s, tools %s, model %s", schema, tools, model);

                    assertThat(answer).as(label).isEqualTo(expected);
                    assertThat(request.outputConfig() != null)
                            .as(label)
                            .isEqualTo(expected != NativeStructuredOutputSupport.INFEASIBLE);
                }
            }
        }
    }

    @Test
    @DisplayName("an unlisted model answers FEASIBLE and its request still carries the schema")
    void testQuerySeparatesCapabilityFromFeasibility() {
        // Folding capability into feasibility would report INFEASIBLE, which a NATIVE policy cannot
        // overrule; folding it into the request would drop a schema that policy chose to send.
        Map<String, Object> incapable = params(INCAPABLE_MODEL);

        assertThat(support(connection(), incapable))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);
        assertThat(
                        connection()
                                .buildRequest(
                                        List.of(ChatMessage.user("hello")),
                                        null,
                                        incapable,
                                        Profile.class)
                                .outputConfig()
                                .textFormat()
                                .type())
                .isEqualTo(OutputFormatType.JSON_SCHEMA);
    }

    @Test
    @DisplayName("the query reads its tools and parameters without consuming them")
    void testQueryDoesNotConsumeItsInputs() {
        // The same tools and parameters go on to build the request the answer was about, so a
        // query that took anything out of either would answer about one request and build another.
        // Both are immutable, so a consuming implementation raises rather than silently differing.
        List<Tool> tools = List.of(new SchemaOnlyTool("{\"type\":\"object\"}"));
        Map<String, Object> modelParams = Map.of("model", CAPABLE_MODEL, "temperature", 0.5);

        connection().supportsNativeStructuredOutput(Profile.class, tools, modelParams);

        assertThat(tools).hasSize(1);
        assertThat(modelParams).isEqualTo(Map.of("model", CAPABLE_MODEL, "temperature", 0.5));
    }

    @Test
    void testReasoningRoundTripPreservesSignatureAndRedactedData() throws Exception {
        ContentBlock signed =
                ContentBlock.fromReasoningContent(
                        software.amazon.awssdk.services.bedrockruntime.model.ReasoningContentBlock
                                .fromReasoningText(
                                        software.amazon.awssdk.services.bedrockruntime.model
                                                .ReasoningTextBlock.builder()
                                                .text("Think first")
                                                .signature("signature")
                                                .build()));
        ContentBlock redacted =
                ContentBlock.fromReasoningContent(
                        software.amazon.awssdk.services.bedrockruntime.model.ReasoningContentBlock
                                .fromRedactedContent(SdkBytes.fromByteArray(new byte[] {1, 2, 3})));
        ConverseResponse response =
                ConverseResponse.builder()
                        .output(
                                ConverseOutput.fromMessage(
                                        Message.builder()
                                                .role(ConversationRole.ASSISTANT)
                                                .content(signed, redacted)
                                                .build()))
                        .build();
        BedrockChatModelConnection connection = connection();
        ChatMessage message = BedrockChatUtils.convertResponse(response);
        assertThat(message.getBlocks()).hasSize(2);
        assertThat(message.getText()).isEmpty();
        message = ChatMessage.fromMap(message.toMap());
        ConverseRequest replay =
                connection.buildRequest(
                        List.of(message), List.of(), Map.of("model", INCAPABLE_MODEL), null);
        assertThat(replay.messages().get(0).content()).containsExactly(signed, redacted);
    }

    @ParameterizedTest
    @MethodSource("invalidInferenceParameters")
    void rejectsInvalidRequestOverrides(String key, Object value) {
        assertThatThrownBy(
                        () ->
                                connection()
                                        .buildRequest(
                                                List.of(ChatMessage.user("hi")),
                                                null,
                                                Map.of("model", CAPABLE_MODEL, key, value),
                                                null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key);
    }

    static Stream<Arguments> invalidInferenceParameters() {
        return Stream.of(
                Arguments.of("temperature", Double.POSITIVE_INFINITY),
                Arguments.of("temperature", -1),
                Arguments.of("max_tokens", "0"),
                Arguments.of("max_tokens", 2.5),
                Arguments.of("max_tokens", new StringBuilder("42")),
                Arguments.of("max_tokens", Long.MAX_VALUE));
    }

    @Test
    void invalidRequestModelsAreRejected() {
        for (Object model : Arrays.asList(null, "", "   ", 42)) {
            Map<String, Object> parameters = new HashMap<>();
            parameters.put("model", model);
            assertThatThrownBy(
                            () ->
                                    connection()
                                            .buildRequest(
                                                    List.of(ChatMessage.user("hi")),
                                                    null,
                                                    parameters,
                                                    null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("model");
        }
    }
}
