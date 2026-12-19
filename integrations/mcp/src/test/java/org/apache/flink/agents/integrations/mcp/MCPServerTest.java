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

package org.apache.flink.agents.integrations.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.integrations.mcp.auth.ApiKeyAuth;
import org.apache.flink.agents.integrations.mcp.auth.BasicAuth;
import org.apache.flink.agents.integrations.mcp.auth.BearerTokenAuth;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnJre;
import org.junit.jupiter.api.condition.JRE;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tests for {@link MCPServer}. */
class MCPServerTest {

    private static final String DEFAULT_ENDPOINT = "http://localhost:8000/mcp";

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    void durationEntryPointsAndSerialization() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Duration timeout = Duration.ofNanos(1_500_000);
        MCPServer built =
                MCPServer.builder(DEFAULT_ENDPOINT)
                        .timeout(timeout)
                        .initialBackoff(Duration.ofMillis(200))
                        .maxBackoff(Duration.ofSeconds(5))
                        .build();
        MCPServer restored = mapper.readValue(mapper.writeValueAsString(built), MCPServer.class);
        assertThat(restored.getTimeout()).isEqualTo(timeout);
        assertThat(restored.getInitialBackoffMs()).isEqualTo(200);
        assertThat(restored.getMaxBackoffMs()).isEqualTo(5000);
        for (Object value : List.of(timeout, "1500 us", "PT0.0015S")) {
            ResourceDescriptor descriptor =
                    ResourceDescriptor.Builder.newBuilder(
                                    "org.apache.flink.agents.integrations.mcp.MCPServer")
                            .addInitialArgument("endpoint", DEFAULT_ENDPOINT)
                            .addInitialArgument("timeout", value)
                            .build();
            descriptor =
                    mapper.readValue(
                            mapper.writeValueAsString(descriptor), ResourceDescriptor.class);
            assertThat(
                            new MCPServer(
                                            descriptor,
                                            TestResourceContexts.fromGetResource(
                                                    (name, type) -> null))
                                    .getTimeout())
                    .isEqualTo(timeout);
        }
        MCPServer numeric =
                mapper.readValue(
                        "{\"endpoint\":\"https://example.com/mcp\",\"timeout\":1500}",
                        MCPServer.class);
        assertThat(numeric.getTimeout()).isEqualTo(Duration.ofMillis(1500));
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    void rejectsInvalidDurations() {
        for (Duration value : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(1))) {
            assertThatThrownBy(() -> MCPServer.builder(DEFAULT_ENDPOINT).timeout(value).build())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (Duration value :
                List.of(
                        Duration.ofNanos(1500000),
                        Duration.ofMillis(-1),
                        Duration.ofSeconds(Long.MAX_VALUE))) {
            assertThatThrownBy(
                            () -> MCPServer.builder(DEFAULT_ENDPOINT).initialBackoff(value).build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("initial_backoff");
            assertThatThrownBy(() -> MCPServer.builder(DEFAULT_ENDPOINT).maxBackoff(value).build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max_backoff");
        }
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Create MCPServer with builder")
    void testBuilderCreation() {
        MCPServer server =
                MCPServer.builder(DEFAULT_ENDPOINT)
                        .header("X-Custom-Header", "value")
                        .timeout(Duration.ofSeconds(30))
                        .auth(new BearerTokenAuth("test-token"))
                        .build();

        assertThat(server.getEndpoint()).isEqualTo("http://localhost:8000/mcp");
        assertThat(server.getHeaders()).containsEntry("X-Custom-Header", "value");
        assertThat(server.getTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(server.getAuth()).isInstanceOf(BearerTokenAuth.class);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Create MCPServer with simple constructor")
    void testSimpleConstructor() {
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);

        assertThat(server.getEndpoint()).isEqualTo(DEFAULT_ENDPOINT);
        assertThat(server.getHeaders()).isEmpty();
        assertThat(server.getTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(server.getAuth()).isNull();
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Read timeout from ResourceDescriptor")
    void testTimeoutFromResourceDescriptor() {
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(
                                "org.apache.flink.agents.integrations.mcp.MCPServer")
                        .addInitialArgument("endpoint", DEFAULT_ENDPOINT)
                        .addInitialArgument("timeout", Duration.ofSeconds(60))
                        .build();

        MCPServer server =
                new MCPServer(
                        descriptor,
                        TestResourceContexts.fromGetResource(
                                (name, type) -> {
                                    throw new UnsupportedOperationException(
                                            "No dependencies expected");
                                }));

        assertThat(server.getTimeout()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Read typed auth from ResourceDescriptor")
    void testAuthFromResourceDescriptor() {
        Map<String, Object> bearerAuth = Map.of("authType", "bearer", "token", "example");
        Map<String, Object> basicAuth =
                Map.of("authType", "basic", "username", "user", "password", "pass");
        Map<String, Object> apiKeyAuth =
                Map.of("authType", "api_key", "headerName", "X-API-Key", "apiKey", "secret");

        MCPServer bearerServer =
                descriptorServer(
                        ResourceDescriptor.Builder.newBuilder(
                                        "org.apache.flink.agents.integrations.mcp.MCPServer")
                                .addInitialArgument("endpoint", DEFAULT_ENDPOINT)
                                .addInitialArgument("auth", bearerAuth)
                                .build());
        MCPServer basicServer =
                descriptorServer(
                        ResourceDescriptor.Builder.newBuilder(
                                        "org.apache.flink.agents.integrations.mcp.MCPServer")
                                .addInitialArgument("endpoint", DEFAULT_ENDPOINT)
                                .addInitialArgument("auth", basicAuth)
                                .build());
        MCPServer apiKeyServer =
                descriptorServer(
                        ResourceDescriptor.Builder.newBuilder(
                                        "org.apache.flink.agents.integrations.mcp.MCPServer")
                                .addInitialArgument("endpoint", DEFAULT_ENDPOINT)
                                .addInitialArgument("auth", apiKeyAuth)
                                .build());

        assertThat(bearerServer.getAuth()).isEqualTo(new BearerTokenAuth("example"));
        assertThat(basicServer.getAuth()).isEqualTo(new BasicAuth("user", "pass"));
        assertThat(apiKeyServer.getAuth()).isEqualTo(new ApiKeyAuth("X-API-Key", "secret"));
    }

    private static MCPServer descriptorServer(ResourceDescriptor descriptor) {
        return new MCPServer(
                descriptor,
                TestResourceContexts.fromGetResource(
                        (name, type) -> {
                            throw new UnsupportedOperationException("No dependencies expected");
                        }));
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Reject malformed auth in ResourceDescriptor")
    void testMalformedAuthFromResourceDescriptor() {
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(
                                "org.apache.flink.agents.integrations.mcp.MCPServer")
                        .addInitialArgument("endpoint", DEFAULT_ENDPOINT)
                        .addInitialArgument("auth", Map.of("authType", "unknown"))
                        .build();

        assertThatThrownBy(() -> descriptorServer(descriptor))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected an Auth or a map whose authType");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Builder with multiple headers")
    void testBuilderWithMultipleHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer token");
        headers.put("X-API-Key", "key123");

        MCPServer server = MCPServer.builder(DEFAULT_ENDPOINT).headers(headers).build();

        assertThat(server.getHeaders()).hasSize(2);
        assertThat(server.getHeaders()).containsEntry("Authorization", "Bearer token");
        assertThat(server.getHeaders()).containsEntry("X-API-Key", "key123");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test different authentication types")
    void testAuthenticationTypes() {
        // Bearer token auth
        MCPServer bearerServer =
                MCPServer.builder(DEFAULT_ENDPOINT).auth(new BearerTokenAuth("my-token")).build();
        assertThat(bearerServer.getAuth()).isInstanceOf(BearerTokenAuth.class);

        // Basic auth
        MCPServer basicServer =
                MCPServer.builder(DEFAULT_ENDPOINT).auth(new BasicAuth("user", "pass")).build();
        assertThat(basicServer.getAuth()).isInstanceOf(BasicAuth.class);

        // API key auth
        MCPServer apiKeyServer =
                MCPServer.builder(DEFAULT_ENDPOINT)
                        .auth(new ApiKeyAuth("X-API-Key", "secret"))
                        .build();
        assertThat(apiKeyServer.getAuth()).isInstanceOf(ApiKeyAuth.class);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Validate HTTP endpoint")
    void testEndpointValidation() {
        // Valid endpoints
        new MCPServer(DEFAULT_ENDPOINT);
        new MCPServer("https://api.example.com/mcp");

        // Null endpoint
        assertThatThrownBy(() -> new MCPServer(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("endpoint");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test resource type")
    void testResourceType() {
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);
        assertThat(server.getResourceType()).isEqualTo(ResourceType.MCP_SERVER);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test equals and hashCode")
    void testEqualsAndHashCode() {
        MCPServer server1 =
                MCPServer.builder(DEFAULT_ENDPOINT).timeout(Duration.ofSeconds(30)).build();

        MCPServer server2 =
                MCPServer.builder(DEFAULT_ENDPOINT).timeout(Duration.ofSeconds(30)).build();

        MCPServer server3 =
                MCPServer.builder(DEFAULT_ENDPOINT).timeout(Duration.ofSeconds(60)).build();

        assertThat(server1).hasSameHashCodeAs(server2).isEqualTo(server2).isNotEqualTo(server3);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test toString")
    void testToString() {
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);
        assertThat(server.toString()).contains("MCPServer");
        assertThat(server.toString()).contains(DEFAULT_ENDPOINT);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("JSON serialization and deserialization")
    void testJsonSerialization() throws Exception {
        MCPServer original =
                MCPServer.builder(DEFAULT_ENDPOINT)
                        .header("X-Custom", "value")
                        .timeout(Duration.ofSeconds(45))
                        .auth(new BearerTokenAuth("test-token"))
                        .build();

        ObjectMapper mapper = new ObjectMapper();
        // Configure to ignore unknown properties during deserialization
        mapper.configure(FAIL_ON_UNKNOWN_PROPERTIES, false);

        String json = mapper.writeValueAsString(original);

        MCPServer deserialized = mapper.readValue(json, MCPServer.class);

        assertThat(deserialized.getEndpoint()).isEqualTo(original.getEndpoint());
        assertThat(deserialized.getHeaders()).isEqualTo(original.getHeaders());
        assertThat(deserialized.getTimeout()).isEqualTo(original.getTimeout());
        assertThat(deserialized.getAuth()).isEqualTo(original.getAuth());
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("JSON serialization with different auth types")
    void testJsonSerializationWithAuth() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        // Bearer token auth
        MCPServer bearerServer =
                MCPServer.builder(DEFAULT_ENDPOINT).auth(new BearerTokenAuth("token")).build();
        String bearerJson = mapper.writeValueAsString(bearerServer);
        MCPServer bearerDeserialized = mapper.readValue(bearerJson, MCPServer.class);
        assertThat(bearerDeserialized.getAuth()).isInstanceOf(BearerTokenAuth.class);

        // Basic auth
        MCPServer basicServer =
                MCPServer.builder(DEFAULT_ENDPOINT).auth(new BasicAuth("user", "pass")).build();
        String basicJson = mapper.writeValueAsString(basicServer);
        MCPServer basicDeserialized = mapper.readValue(basicJson, MCPServer.class);
        assertThat(basicDeserialized.getAuth()).isInstanceOf(BasicAuth.class);

        // API key auth
        MCPServer apiKeyServer =
                MCPServer.builder(DEFAULT_ENDPOINT)
                        .auth(new ApiKeyAuth("X-API-Key", "secret"))
                        .build();
        String apiKeyJson = mapper.writeValueAsString(apiKeyServer);
        MCPServer apiKeyDeserialized = mapper.readValue(apiKeyJson, MCPServer.class);
        assertThat(apiKeyDeserialized.getAuth()).isInstanceOf(ApiKeyAuth.class);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Headers are immutable from outside")
    void testHeadersImmutability() {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Test", "value");

        MCPServer server = MCPServer.builder(DEFAULT_ENDPOINT).headers(headers).build();

        // Modify original map
        headers.put("X-New", "new-value");

        // Server should not be affected
        assertThat(server.getHeaders()).hasSize(1);
        assertThat(server.getHeaders()).doesNotContainKey("X-New");

        // Modify returned map
        Map<String, String> returnedHeaders = server.getHeaders();
        returnedHeaders.put("X-Another", "another-value");

        // Server should not be affected
        assertThat(server.getHeaders()).hasSize(1);
        assertThat(server.getHeaders()).doesNotContainKey("X-Another");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    void closingToolsAndPromptsLeavesTheirSharedServerOpen() throws Exception {
        MCPServer server = mock(MCPServer.class);
        MCPTool tool = new MCPTool(new ToolMetadata("add", "Add numbers", "{}"), server);
        MCPPrompt prompt = new MCPPrompt("ask_sum", "Ask for a sum", Map.of(), server);

        tool.close();
        prompt.close();

        verify(server, never()).close();
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Close server gracefully")
    void testClose() {
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);
        // Should not throw any exception
        server.close();
        server.close(); // Calling twice should be safe
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Default retry configuration")
    void testDefaultRetryConfiguration() {
        MCPServer server = MCPServer.builder(DEFAULT_ENDPOINT).build();

        assertThat(server.getMaxRetries()).isEqualTo(3);
        assertThat(server.getInitialBackoffMs()).isEqualTo(100);
        assertThat(server.getMaxBackoffMs()).isEqualTo(10000);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Custom retry configuration via builder")
    void testCustomRetryConfiguration() {
        MCPServer server =
                MCPServer.builder(DEFAULT_ENDPOINT)
                        .maxRetries(5)
                        .initialBackoff(Duration.ofMillis(200))
                        .maxBackoff(Duration.ofMillis(5000))
                        .build();

        assertThat(server.getMaxRetries()).isEqualTo(5);
        assertThat(server.getInitialBackoffMs()).isEqualTo(200);
        assertThat(server.getMaxBackoffMs()).isEqualTo(5000);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("listPrompts returns empty list when server does not support prompts")
    void testListPromptsReturnsEmptyWhenNotSupported() throws Exception {
        MCPServer server = MCPServer.builder(DEFAULT_ENDPOINT).build();
        // Inject a client that declares no prompt capability, so supportsPrompts() is false
        // without connecting to a real endpoint. The test must not depend on localhost:8000.
        McpSyncClient client = mock(McpSyncClient.class);
        when(client.getServerCapabilities()).thenReturn(null);
        Field clientField = MCPServer.class.getDeclaredField("client");
        clientField.setAccessible(true);
        clientField.set(server, client);

        assertThat(server.supportsPrompts()).isFalse();
        assertThat(server.listPrompts()).isEmpty();
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    void protocolToolErrorIsNotReturnedAsSuccessfulContent() {
        McpSchema.CallToolResult result =
                McpSchema.CallToolResult.builder()
                        .addTextContent("business failure")
                        .addContent(new McpSchema.ImageContent(null, "iVBORw0KGgo=", "image/png"))
                        .addContent(
                                new McpSchema.EmbeddedResource(
                                        null,
                                        new McpSchema.BlobResourceContents(
                                                "file:///report.bin", null, "/wA=")))
                        .addTextContent("try again later")
                        .isError(true)
                        .build();

        assertThatThrownBy(() -> MCPServer.extractToolContent("lookup", result))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "MCP tool 'lookup' returned an error: business failure\ntry again later");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    void successfulProtocolToolResultReturnsContent() {
        McpSchema.CallToolResult result =
                McpSchema.CallToolResult.builder().addTextContent("result").build();

        assertThat(MCPServer.extractToolContent("lookup", result))
                .containsExactly(new TextBlock("result"));
    }
}
