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

package org.apache.flink.agenticstreams.integrations.mcp;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.apache.flink.agenticstreams.api.RetryExecutor;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.integrations.mcp.auth.ApiKeyAuth;
import org.apache.flink.agenticstreams.integrations.mcp.auth.Auth;
import org.apache.flink.agenticstreams.integrations.mcp.auth.BasicAuth;
import org.apache.flink.agenticstreams.integrations.mcp.auth.BearerTokenAuth;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Resource representing an MCP server and exposing its tools/prompts.
 *
 * <p>This is a logical container for MCP tools and prompts; it is not directly invokable. It uses
 * the official MCP Java SDK to communicate with MCP servers via HTTP/SSE.
 *
 * <p>Authentication is supported through the {@link Auth} interface with multiple implementations:
 *
 * <ul>
 *   <li>{@link BearerTokenAuth} - For OAuth 2.0 and JWT tokens
 *   <li>{@link BasicAuth} - For username/password authentication
 *   <li>{@link ApiKeyAuth} - For API key authentication via custom headers
 * </ul>
 *
 * <p>Example with OAuth authentication:
 *
 * <pre>{@code
 * MCPServer server = MCPServer.builder("https://api.example.com/mcp")
 *     .auth(new BearerTokenAuth(token))
 *     .timeout(Duration.ofSeconds(30))
 *     .build();
 *
 * List<MCPTool> tools = server.listTools();
 * server.close();
 * }</pre>
 *
 * <p>Reference: <a href="https://modelcontextprotocol.io/sdk/java/mcp-client">MCP Java Client</a>
 */
@JsonDeserialize(builder = MCPServer.Builder.class)
public class MCPServer extends Resource {

    private static final String FIELD_ENDPOINT = "endpoint";
    private static final String FIELD_HEADERS = "headers";
    private static final String FIELD_TIMEOUT = "timeout";
    private static final String FIELD_AUTH = "auth";
    private static final String FIELD_MAX_RETRIES = "maxRetries";
    private static final String FIELD_INITIAL_BACKOFF = "initialBackoff";
    private static final String FIELD_MAX_BACKOFF = "maxBackoff";

    @JsonProperty(FIELD_ENDPOINT)
    private final String endpoint;

    @JsonProperty(FIELD_HEADERS)
    private final Map<String, String> headers;

    @JsonProperty(FIELD_TIMEOUT)
    @JsonSerialize(using = ToStringSerializer.class)
    private final Duration timeout;

    @JsonProperty(FIELD_AUTH)
    private final Auth auth;

    private final int maxRetries;

    private final long initialBackoffMs;

    private final long maxBackoffMs;

    @JsonIgnore private transient RetryExecutor retryExecutor;

    @JsonIgnore private transient McpSyncClient client;

    /** Builder for MCPServer with fluent API. */
    @JsonIgnoreProperties("resourceContext")
    public static class Builder {
        // Keep JSON scalars uncoerced until the same parser used by descriptors sees them.
        @JsonAnySetter private final Map<String, Object> arguments = new HashMap<>();
        private final Map<String, String> headers = new HashMap<>();

        private Builder option(String key, Object value) {
            arguments.put(key, value);
            return this;
        }

        public Builder endpoint(String endpoint) {
            return option(FIELD_ENDPOINT, endpoint);
        }

        public Builder header(String key, String value) {
            headers.put(key, value);
            return option(FIELD_HEADERS, headers);
        }

        public Builder headers(Map<String, String> headers) {
            if (headers == null) {
                this.headers.clear();
            } else {
                this.headers.putAll(headers);
            }
            return option(FIELD_HEADERS, this.headers);
        }

        public Builder timeout(Duration timeout) {
            return option(FIELD_TIMEOUT, timeout);
        }

        @JsonProperty(FIELD_AUTH)
        public Builder auth(Auth auth) {
            return option(FIELD_AUTH, auth);
        }

        public Builder maxRetries(int maxRetries) {
            return option(MCPServerConfiguration.MAX_RETRIES.getKey(), maxRetries);
        }

        public Builder initialBackoff(Duration backoff) {
            return option(MCPServerConfiguration.INITIAL_BACKOFF.getKey(), backoff);
        }

        public Builder maxBackoff(Duration backoff) {
            return option(MCPServerConfiguration.MAX_BACKOFF.getKey(), backoff);
        }

        public MCPServer build() {
            return new MCPServer(null, null, arguments);
        }
    }

    public MCPServer(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(descriptor, resourceContext, descriptor.getInitialArguments());
    }

    private MCPServer(
            ResourceDescriptor descriptor, ResourceContext context, Map<String, Object> arguments) {
        super(descriptor, context);
        MCPServerConfiguration config = new MCPServerConfiguration(arguments);
        endpoint = config.get(MCPServerConfiguration.ENDPOINT);
        Map<String, String> customHeaders = config.get(MCPServerConfiguration.HEADERS);
        headers = customHeaders == null ? new HashMap<>() : customHeaders;
        timeout = config.get(MCPServerConfiguration.TIMEOUT);
        auth = config.get(MCPServerConfiguration.AUTH);
        maxRetries = config.get(MCPServerConfiguration.MAX_RETRIES);
        initialBackoffMs = config.get(MCPServerConfiguration.INITIAL_BACKOFF).toMillis();
        maxBackoffMs = config.get(MCPServerConfiguration.MAX_BACKOFF).toMillis();
    }

    /** Creates a server with default timeouts and retry settings. */
    public MCPServer(String endpoint) {
        this(null, null, builder(endpoint).arguments);
    }

    /** Creates a server with explicit settings. Use the builder to omit individual options. */
    public MCPServer(
            String endpoint,
            Map<String, String> headers,
            Duration timeout,
            Auth auth,
            Integer maxRetries,
            Duration initialBackoff,
            Duration maxBackoff) {
        this(
                null,
                null,
                builder(endpoint)
                        .headers(headers)
                        .timeout(timeout)
                        .auth(auth)
                        .option(MCPServerConfiguration.MAX_RETRIES.getKey(), maxRetries)
                        .initialBackoff(initialBackoff)
                        .maxBackoff(maxBackoff)
                        .arguments);
    }

    public static Builder builder(String endpoint) {
        return new Builder().endpoint(endpoint);
    }

    @Override
    @JsonIgnore
    public ResourceType getResourceType() {
        return ResourceType.MCP_SERVER;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public Map<String, String> getHeaders() {
        return new HashMap<>(headers);
    }

    public Duration getTimeout() {
        return timeout;
    }

    public Auth getAuth() {
        return auth;
    }

    @JsonProperty(FIELD_MAX_RETRIES)
    public int getMaxRetries() {
        return maxRetries;
    }

    @JsonProperty(FIELD_INITIAL_BACKOFF)
    public long getInitialBackoffMs() {
        return initialBackoffMs;
    }

    @JsonProperty(FIELD_MAX_BACKOFF)
    public long getMaxBackoffMs() {
        return maxBackoffMs;
    }

    @JsonIgnore
    private synchronized RetryExecutor getRetryExecutor() {
        if (retryExecutor == null) {
            retryExecutor =
                    RetryExecutor.builder()
                            .maxRetries(maxRetries)
                            .initialBackoffMs(initialBackoffMs)
                            .maxBackoffMs(maxBackoffMs)
                            .build();
        }
        return retryExecutor;
    }

    /**
     * Get or create a synchronized MCP client.
     *
     * @return The MCP sync client
     */
    @JsonIgnore
    private synchronized McpSyncClient getClient() {
        if (client == null) {
            client = getRetryExecutor().execute(this::createClient, "createClient");
        }
        return client;
    }

    /**
     * Create a new MCP client with the configured transport.
     *
     * @return A new MCP sync client
     */
    private McpSyncClient createClient() {
        var requestBuilder = HttpRequest.newBuilder().timeout(timeout);

        // Add custom headers
        headers.forEach(requestBuilder::header);

        // Apply authentication if configured
        if (auth != null) {
            auth.applyAuth(requestBuilder);
        }

        // Create transport based on type
        var transport =
                HttpClientStreamableHttpTransport.builder(endpoint)
                        .endpoint(endpoint)
                        .connectTimeout(timeout)
                        .requestBuilder(requestBuilder)
                        .build();

        // Build and initialize the client
        var mcpClient =
                McpClient.sync(transport)
                        .requestTimeout(timeout)
                        .initializationTimeout(timeout)
                        .build();

        mcpClient.initialize();
        return mcpClient;
    }

    /**
     * Check if the MCP server supports prompts based on its declared capabilities.
     *
     * @return true if the server declared prompt capabilities during initialization
     */
    public boolean supportsPrompts() {
        try {
            McpSyncClient mcpClient = getClient();
            McpSchema.ServerCapabilities caps = mcpClient.getServerCapabilities();
            return caps != null && caps.prompts() != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * List available tools from the MCP server.
     *
     * @return List of MCPTool instances
     */
    public List<MCPTool> listTools() {
        return getRetryExecutor()
                .execute(
                        () -> {
                            McpSyncClient mcpClient = getClient();
                            McpSchema.ListToolsResult toolsResult = mcpClient.listTools();

                            List<MCPTool> tools = new ArrayList<>();
                            for (McpSchema.Tool toolData : toolsResult.tools()) {
                                ToolMetadata metadata =
                                        new ToolMetadata(
                                                toolData.name(),
                                                toolData.description() != null
                                                        ? toolData.description()
                                                        : "",
                                                serializeInputSchema(toolData.inputSchema()));

                                MCPTool tool = new MCPTool(metadata, this);
                                tools.add(tool);
                            }

                            return tools;
                        },
                        "listTools");
    }

    /**
     * Get a specific tool by name.
     *
     * @param name The tool name
     * @return The MCPTool instance
     * @throws IllegalArgumentException if tool not found
     */
    public MCPTool getTool(String name) {
        List<MCPTool> tools = listTools();
        return tools.stream()
                .filter(tool -> tool.getName().equals(name))
                .findFirst()
                .orElseThrow(
                        () ->
                                new IllegalArgumentException(
                                        "Tool '"
                                                + name
                                                + "' not found on MCP server at "
                                                + endpoint));
    }

    /**
     * Get tool metadata by name.
     *
     * @param name The tool name
     * @return The ToolMetadata
     */
    public ToolMetadata getToolMetadata(String name) {
        return getTool(name).getMetadata();
    }

    /**
     * Call a tool on the MCP server.
     *
     * @param toolName The name of the tool to call
     * @param arguments The arguments to pass to the tool
     * @return The result's content as text and media blocks, in order
     * @throws IllegalStateException if the MCP response reports a protocol-level tool error
     * @throws IllegalArgumentException if an embedded blob resource has no media type
     */
    public List<DataContentBlock> callTool(String toolName, Map<String, Object> arguments) {
        McpSchema.CallToolResult result =
                getRetryExecutor()
                        .execute(
                                () -> {
                                    McpSyncClient mcpClient = getClient();
                                    McpSchema.CallToolRequest request =
                                            new McpSchema.CallToolRequest(
                                                    toolName,
                                                    arguments != null
                                                            ? arguments
                                                            : new HashMap<>());
                                    return mcpClient.callTool(request);
                                },
                                "callTool:" + toolName);
        return extractToolContent(toolName, result);
    }

    /** An error the MCP server itself reported as the result of a tool call. */
    static final class ToolErrorException extends IllegalStateException {
        private ToolErrorException(String message) {
            super(message);
        }
    }

    static List<DataContentBlock> extractToolContent(
            String toolName, McpSchema.CallToolResult callToolResult) {
        if (Boolean.TRUE.equals(callToolResult.isError())) {
            // Report only the text items, so media payloads stay out of the error message.
            String text =
                    callToolResult.content().stream()
                            .filter(McpSchema.TextContent.class::isInstance)
                            .map(item -> ((McpSchema.TextContent) item).text())
                            .collect(Collectors.joining("\n"));
            throw new ToolErrorException("MCP tool '" + toolName + "' returned an error: " + text);
        }
        List<DataContentBlock> blocks = new ArrayList<>();
        for (McpSchema.Content item : callToolResult.content()) {
            blocks.add(MCPContentExtractor.toContentBlock(item));
        }
        return blocks;
    }

    /**
     * List available prompts from the MCP server.
     *
     * @return List of MCPPrompt instances
     */
    public List<MCPPrompt> listPrompts() {
        if (!supportsPrompts()) {
            return Collections.emptyList();
        }
        return getRetryExecutor()
                .execute(
                        () -> {
                            McpSyncClient mcpClient = getClient();
                            McpSchema.ListPromptsResult promptsResult = mcpClient.listPrompts();

                            List<MCPPrompt> prompts = new ArrayList<>();
                            for (McpSchema.Prompt promptData : promptsResult.prompts()) {
                                Map<String, MCPPrompt.PromptArgument> argumentsMap =
                                        new HashMap<>();
                                if (promptData.arguments() != null) {
                                    for (var arg : promptData.arguments()) {
                                        argumentsMap.put(
                                                arg.name(),
                                                new MCPPrompt.PromptArgument(
                                                        arg.name(),
                                                        arg.description(),
                                                        arg.required()));
                                    }
                                }

                                MCPPrompt prompt =
                                        new MCPPrompt(
                                                promptData.name(),
                                                promptData.description(),
                                                argumentsMap,
                                                this);
                                prompts.add(prompt);
                            }

                            return prompts;
                        },
                        "listPrompts");
    }

    /**
     * Get a prompt by name with optional arguments.
     *
     * @param name The prompt name
     * @param arguments Optional arguments for the prompt
     * @return List of chat messages
     */
    public List<ChatMessage> getPrompt(String name, Map<String, Object> arguments) {
        return getRetryExecutor()
                .execute(
                        () -> {
                            McpSyncClient mcpClient = getClient();
                            McpSchema.GetPromptRequest request =
                                    new McpSchema.GetPromptRequest(
                                            name, arguments != null ? arguments : new HashMap<>());
                            McpSchema.GetPromptResult result = mcpClient.getPrompt(request);

                            List<ChatMessage> chatMessages = new ArrayList<>();
                            for (var message : result.messages()) {
                                if (message.content() instanceof McpSchema.TextContent) {
                                    var textContent = (McpSchema.TextContent) message.content();
                                    MessageRole role =
                                            MessageRole.valueOf(
                                                    message.role().name().toUpperCase());
                                    chatMessages.add(new ChatMessage(role, textContent.text()));
                                }
                            }

                            return chatMessages;
                        },
                        "getPrompt:" + name);
    }

    /** Close the MCP client and clean up resources. */
    public void close() {
        if (client != null) {
            try {
                client.closeGracefully();
            } catch (Exception e) {
                // Ignore exceptions during cleanup
            } finally {
                client = null;
            }
        }
    }

    /** Serialize input schema to JSON string. */
    private String serializeInputSchema(Object inputSchema) {
        if (inputSchema == null) {
            return "{\"type\":\"object\",\"properties\":{}}";
        }
        try {
            return new ObjectMapper().writeValueAsString(inputSchema);
        } catch (Exception e) {
            return "{\"type\":\"object\",\"properties\":{}}";
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        MCPServer that = (MCPServer) o;
        return timeout.equals(that.timeout)
                && getMaxRetries() == that.getMaxRetries()
                && getInitialBackoffMs() == that.getInitialBackoffMs()
                && getMaxBackoffMs() == that.getMaxBackoffMs()
                && Objects.equals(endpoint, that.endpoint)
                && Objects.equals(headers, that.headers)
                && Objects.equals(auth, that.auth);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                endpoint,
                headers,
                timeout,
                auth,
                getMaxRetries(),
                getInitialBackoffMs(),
                getMaxBackoffMs());
    }

    @Override
    public String toString() {
        return String.format("MCPServer{endpoint='%s'}", endpoint);
    }
}
