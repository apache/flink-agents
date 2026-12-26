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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.apache.flink.agents.api.chat.messages.AudioBlock;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.chat.messages.DocumentBlock;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.apache.flink.agents.api.trace.ToolExecutionMetadataKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnJre;
import org.junit.jupiter.api.condition.JRE;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link MCPTool}. */
class MCPToolTest {

    private static final String DEFAULT_ENDPOINT = "http://localhost:8000/mcp";
    private static final String IMAGE = "iVBORw0KGgo=";
    private static final String AUDIO = "UklGRiQAAABXQVZF";
    private static final String PDF = "JVBERi0xLjQK";
    private static final TextBlock GENERIC_FAILURE =
            new TextBlock("Error calling MCP tool 'lookup'.");

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName(
            "JSON round-trip works because @JsonIgnore on Tool getters prevents redundant fields")
    void testJsonDeserializationWithDefaultMapper() throws Exception {
        ToolMetadata metadata = new ToolMetadata("add", "Add two numbers", "{\"type\":\"object\"}");
        MCPServer server = MCPServer.builder(DEFAULT_ENDPOINT).build();
        MCPTool original = new MCPTool(metadata, server);

        // Use a default ObjectMapper — @JsonIgnore on Tool.getName()/getDescription()/
        // getResourceType() prevents these from being serialized, so deserialization
        // succeeds without needing @JsonIgnoreProperties on MCPTool.
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(original);

        // Verify redundant top-level fields are not serialized
        // (name/description inside metadata are expected)
        com.fasterxml.jackson.databind.JsonNode tree = mapper.readTree(json);
        assertThat(tree.has("name")).isFalse();
        assertThat(tree.has("description")).isFalse();
        assertThat(tree.has("resourceType")).isFalse();

        MCPTool deserialized = mapper.readValue(json, MCPTool.class);

        assertThat(deserialized.getName()).isEqualTo("add");
        assertThat(deserialized.getMetadata()).isEqualTo(metadata);
        assertThat(deserialized.getMcpServer()).isEqualTo(server);
        assertThat(deserialized.getMcpServerName()).isNull();
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Create MCPTool with metadata and server")
    void testCreation() {
        ToolMetadata metadata = new ToolMetadata("add", "Add two numbers", "{\"type\":\"object\"}");
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);

        MCPTool tool = new MCPTool(metadata, server);

        assertThat(tool.getName()).isEqualTo("add");
        assertThat(tool.getMetadata()).isEqualTo(metadata);
        assertThat(tool.getMcpServer()).isEqualTo(server);
        assertThat(tool.getToolType()).isEqualTo(ToolType.MCP);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test tool metadata access")
    void testToolMetadataAccess() {
        ToolMetadata metadata =
                new ToolMetadata(
                        "calculator",
                        "Calculate mathematical expressions",
                        "{\"type\":\"object\",\"properties\":{\"expression\":{\"type\":\"string\"}}}");
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);

        MCPTool tool = new MCPTool(metadata, server);

        assertThat(tool.getMetadata()).isEqualTo(metadata);
        assertThat(tool.getMetadata().getName()).isEqualTo("calculator");
        assertThat(tool.getMetadata().getDescription())
                .isEqualTo("Calculate mathematical expressions");
        assertThat(tool.getMetadata().getInputSchema()).contains("expression");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test tool name and description getters")
    void testToolGetters() {
        ToolMetadata metadata =
                new ToolMetadata("multiply", "Multiply two numbers", "{\"type\":\"object\"}");
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);

        MCPTool tool = new MCPTool(metadata, server);

        assertThat(tool.getName()).isEqualTo("multiply");
        assertThat(tool.getDescription()).isEqualTo("Multiply two numbers");
        assertThat(tool.getMcpServer()).isEqualTo(server);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test equals and hashCode")
    void testEqualsAndHashCode() {
        ToolMetadata metadata1 = new ToolMetadata("tool1", "Description", "{\"type\":\"object\"}");
        MCPServer server1 = new MCPServer(DEFAULT_ENDPOINT);

        MCPTool tool1 = new MCPTool(metadata1, server1);
        MCPTool tool2 = new MCPTool(metadata1, server1);

        ToolMetadata metadata2 = new ToolMetadata("tool2", "Description", "{\"type\":\"object\"}");
        MCPTool tool3 = new MCPTool(metadata2, server1);

        assertThat(tool1).isEqualTo(tool2).hasSameHashCodeAs(tool2).isNotEqualTo(tool3);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test toString")
    void testToString() {
        ToolMetadata metadata = new ToolMetadata("add", "Add numbers", "{\"type\":\"object\"}");
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);
        MCPTool tool = new MCPTool(metadata, server);

        String str = tool.toString();
        assertThat(str).contains("MCPTool").contains("add").contains(DEFAULT_ENDPOINT);
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("JSON serialization and deserialization")
    void testJsonSerialization() throws Exception {
        ToolMetadata metadata =
                new ToolMetadata("multiply", "Multiply two numbers", "{\"type\":\"object\"}");
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);
        MCPTool original = new MCPTool(metadata, server, "testMcpServer");

        ObjectMapper mapper = new ObjectMapper();
        // Configure to ignore unknown properties during deserialization
        mapper.configure(FAIL_ON_UNKNOWN_PROPERTIES, false);

        String json = mapper.writeValueAsString(original);

        MCPTool deserialized = mapper.readValue(json, MCPTool.class);

        assertThat(deserialized.getName()).isEqualTo(original.getName());
        assertThat(deserialized.getMetadata()).isEqualTo(original.getMetadata());
        assertThat(deserialized.getMcpServer()).isEqualTo(original.getMcpServer());
        assertThat(deserialized.getMcpServerName()).isEqualTo("testMcpServer");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Test tool with complex input schema")
    void testToolWithComplexSchema() {
        String complexSchema =
                "{\"type\":\"object\",\"properties\":{"
                        + "\"param1\":{\"type\":\"string\",\"description\":\"First parameter\"},"
                        + "\"param2\":{\"type\":\"number\",\"description\":\"Second parameter\"},"
                        + "\"param3\":{\"type\":\"boolean\",\"description\":\"Third parameter\"}"
                        + "},\"required\":[\"param1\",\"param2\"]}";

        ToolMetadata metadata =
                new ToolMetadata("complexTool", "Tool with complex schema", complexSchema);
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);

        MCPTool tool = new MCPTool(metadata, server);

        assertThat(tool.getMetadata().getInputSchema()).contains("param1");
        assertThat(tool.getMetadata().getInputSchema()).contains("param2");
        assertThat(tool.getMetadata().getInputSchema()).contains("param3");
        assertThat(tool.getMetadata().getInputSchema()).contains("required");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("Execution metadata contains MCP server context")
    void executionMetadataContainsMcpServerContext() {
        ToolMetadata metadata = new ToolMetadata("add", "Add two numbers", "{\"type\":\"object\"}");
        MCPServer server = new MCPServer(DEFAULT_ENDPOINT);

        MCPTool tool = new MCPTool(metadata, server, "testMcpServer");

        assertThat(tool.getToolExecutionMetadata(new ToolParameters(Map.of())))
                .containsEntry(ToolExecutionMetadataKeys.MCP_SERVER, "testMcpServer");
    }

    /** Calls an MCP tool whose server answers with {@code result}, without a network. */
    private static ToolResponse callWithResult(McpSchema.CallToolResult result) {
        MCPServer server =
                new MCPServer(DEFAULT_ENDPOINT) {
                    @Override
                    public List<DataContentBlock> callTool(
                            String toolName, Map<String, Object> arguments) {
                        return MCPServer.extractToolContent(toolName, result);
                    }
                };
        ToolMetadata metadata =
                new ToolMetadata("lookup", "Look up a value", "{\"type\":\"object\"}");
        return new MCPTool(metadata, server).call(new ToolParameters(Map.of("query", "flink")));
    }

    /** Calls an MCP tool over HTTP on a server that answers every tool call with {@code answer}. */
    private static ToolResponse callOverHttp(String answer) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext(
                "/mcp",
                exchange -> {
                    JsonNode request = mapper.readTree(exchange.getRequestBody().readAllBytes());
                    if (!request.has("id")) {
                        int status = "POST".equals(exchange.getRequestMethod()) ? 202 : 405;
                        exchange.sendResponseHeaders(status, -1);
                        exchange.close();
                        return;
                    }
                    String outcome =
                            "initialize".equals(request.get("method").asText())
                                    ? "\"result\":{\"protocolVersion\":"
                                            + request.at("/params/protocolVersion")
                                            + ",\"capabilities\":{\"tools\":{}},"
                                            + "\"serverInfo\":{\"name\":\"s\",\"version\":\"1\"}}"
                                    : answer;
                    byte[] body =
                            ("{\"jsonrpc\":\"2.0\",\"id\":"
                                            + request.get("id")
                                            + ","
                                            + outcome
                                            + "}")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        http.start();
        try {
            return callEndpoint("http://127.0.0.1:" + http.getAddress().getPort() + "/mcp");
        } finally {
            http.stop(0);
        }
    }

    private static ToolResponse callEndpoint(String endpoint) {
        MCPServer server = MCPServer.builder(endpoint).maxRetries(0).build();
        try {
            return new MCPTool(new ToolMetadata("lookup", "", "{\"type\":\"object\"}"), server)
                    .call(new ToolParameters(Map.of()));
        } finally {
            server.close();
        }
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("an error result from a real server is shown to the model")
    void serverErrorResultReachesTheModel() throws Exception {
        ToolResponse response =
                callOverHttp(
                        "\"result\":{\"isError\":true,"
                                + "\"content\":[{\"type\":\"text\",\"text\":\"no such item\"}]}");

        assertThat(response)
                .isEqualTo(
                        ToolResponse.error(
                                "Error calling MCP tool 'lookup': "
                                        + "MCP tool 'lookup' returned an error: no such item"));
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("a JSON-RPC error is kept from the model")
    void protocolErrorHidesTheReasonFromTheModel() throws Exception {
        ToolResponse response =
                callOverHttp("\"error\":{\"code\":-32603,\"message\":\"database down\"}");

        assertThat(response.getBlocks()).containsExactly(GENERIC_FAILURE);
        assertThat(response.getError()).contains("database down");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("a connection failure is kept from the model")
    void connectionFailureHidesTheReasonFromTheModel() throws Exception {
        String endpoint;
        try (ServerSocket socket = new ServerSocket(0)) {
            endpoint = "http://127.0.0.1:" + socket.getLocalPort() + "/mcp";
        }

        ToolResponse response = callEndpoint(endpoint);

        assertThat(response.getBlocks()).containsExactly(GENERIC_FAILURE);
        assertThat(response.getError()).startsWith("Operation 'callTool:lookup' failed");
    }

    private static McpSchema.EmbeddedResource blob(String uri, String mimeType, String data) {
        return new McpSchema.EmbeddedResource(
                null, new McpSchema.BlobResourceContents(uri, mimeType, data));
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("call returns one block per MCP content item, in order")
    void callReturnsBlocksInOrder() {
        McpSchema.CallToolResult result =
                McpSchema.CallToolResult.builder()
                        .addTextContent("before")
                        .addContent(new McpSchema.ImageContent(null, IMAGE, "image/png"))
                        .addTextContent("between")
                        .addContent(new McpSchema.AudioContent(null, AUDIO, "audio/wav"))
                        .addContent(blob("file:///report.pdf", "application/pdf", PDF))
                        .addContent(blob("file:///chart.png", "image/png; name=chart", IMAGE))
                        .addContent(
                                new McpSchema.EmbeddedResource(
                                        null,
                                        new McpSchema.TextResourceContents(
                                                "file:///notes.txt", "text/plain", "notes")))
                        .build();

        ToolResponse response = callWithResult(result);

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getBlocks())
                .containsExactly(
                        new TextBlock("before"),
                        ImageBlock.fromBase64("image/png", IMAGE),
                        new TextBlock("between"),
                        AudioBlock.fromBase64("audio/wav", AUDIO),
                        DocumentBlock.fromBase64("application/pdf", PDF),
                        ImageBlock.fromBase64("image/png; name=chart", IMAGE),
                        new TextBlock("notes"));
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("a text-only result is plain text blocks, not a JSON array")
    void textOnlyResultIsPlainText() {
        McpSchema.CallToolResult result =
                McpSchema.CallToolResult.builder().addTextContent("a").addTextContent("b").build();

        ToolResponse response = callWithResult(result);

        assertThat(response.getBlocks()).containsExactly(new TextBlock("a"), new TextBlock("b"));
        assertThat(response.getText()).isEqualTo("ab");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("a tool error reports its text items and leaves out media")
    void toolErrorLeavesOutMedia() {
        McpSchema.CallToolResult result =
                McpSchema.CallToolResult.builder()
                        .addTextContent("business failure")
                        .addContent(new McpSchema.ImageContent(null, IMAGE, "image/png"))
                        .isError(true)
                        .build();

        ToolResponse response = callWithResult(result);

        assertThat(response.isError()).isTrue();
        assertThat(response.getError())
                .isEqualTo(
                        "Error calling MCP tool 'lookup': "
                                + "MCP tool 'lookup' returned an error: business failure");
        assertThat(response.getBlocks()).containsExactly(new TextBlock(response.getError()));
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("a blob resource without a media type fails the call")
    void blobWithoutMediaTypeFailsTheCall() {
        McpSchema.CallToolResult result =
                McpSchema.CallToolResult.builder()
                        .addContent(blob("file:///report.bin", null, PDF))
                        .build();

        ToolResponse response = callWithResult(result);

        assertThat(response.getBlocks()).containsExactly(GENERIC_FAILURE);
        assertThat(response.getError())
                .isEqualTo("An embedded MCP blob resource has no media type (mimeType).");
    }

    @Test
    @DisabledOnJre(JRE.JAVA_11)
    @DisplayName("an MCP image result fails the text-only media check")
    void imageResultFailsTextOnlyMediaCheck() {
        McpSchema.CallToolResult result =
                McpSchema.CallToolResult.builder()
                        .addContent(new McpSchema.ImageContent(null, IMAGE, "image/png"))
                        .build();
        ChatMessage message =
                ChatMessage.tool(
                        callWithResult(result).withCall("call-1", "lookup").toResultBlock());

        assertThatThrownBy(
                        () ->
                                UnsupportedContentBlockException.rejectMedia(
                                        "IBM watsonx.ai", List.of(message)))
                .isInstanceOf(UnsupportedContentBlockException.class)
                .hasMessage(
                        "IBM watsonx.ai cannot send an image block (image/png, base64 source): "
                                + "this integration sends text only.");
    }
}
