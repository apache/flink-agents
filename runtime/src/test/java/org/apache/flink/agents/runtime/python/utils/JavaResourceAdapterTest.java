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
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.flink.agents.runtime.python.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.annotation.Tool;
import org.apache.flink.agents.api.annotation.ToolParam;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameterSource;
import org.apache.flink.agents.plan.tools.FunctionTool;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class JavaResourceAdapterTest {

    @Test
    void withResourceContextRebindsChildContextAndReusesMatchingOrNullContext() throws Exception {
        ResourceContext rootContext = mock(ResourceContext.class);
        ResourceContext childContext = mock(ResourceContext.class);
        Resource rootResource = mock(Resource.class);
        Resource childResource = mock(Resource.class);
        when(rootContext.getResource("conn", ResourceType.EMBEDDING_MODEL_CONNECTION))
                .thenReturn(rootResource);
        when(childContext.getResource("conn", ResourceType.EMBEDDING_MODEL_CONNECTION))
                .thenReturn(childResource);

        JavaResourceAdapter rootAdapter =
                new JavaResourceAdapter(
                        rootContext, Thread.currentThread().getContextClassLoader());

        assertThat(rootAdapter.withResourceContext(null)).isSameAs(rootAdapter);
        assertThat(rootAdapter.withResourceContext(rootContext)).isSameAs(rootAdapter);

        JavaResourceAdapter childAdapter = rootAdapter.withResourceContext(childContext);
        assertThat(childAdapter).isNotSameAs(rootAdapter);
        assertThat(
                        childAdapter.getResource(
                                "conn", ResourceType.EMBEDDING_MODEL_CONNECTION.getValue()))
                .isSameAs(childResource);
        assertThat(
                        rootAdapter.getResource(
                                "conn", ResourceType.EMBEDDING_MODEL_CONNECTION.getValue()))
                .isSameAs(rootResource);
    }

    @Test
    void exposesSubagentToolMetadataWithoutPassingTheExecutableAcrossTheBridge() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        FunctionTool tool = mock(FunctionTool.class);
        when(tool.getMetadata())
                .thenReturn(
                        new ToolMetadata("_subagent_child", "Delegate", "{\"type\":\"object\"}"));
        when(context.getSubagentTool("child")).thenReturn(tool);
        JavaResourceAdapter adapter = new JavaResourceAdapter(context, getClass().getClassLoader());
        JsonNode metadata = new ObjectMapper().readTree(adapter.getSubagentToolMetadata("child"));
        assertThat(metadata.get("name").asText()).isEqualTo("_subagent_child");
        assertThat(metadata.get("description").asText()).isEqualTo("Delegate");
        assertThat(metadata.get("inputSchema").asText()).isEqualTo("{\"type\":\"object\"}");
    }

    @Test
    void restoresOrderedDataBlockBatches() {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(null, Thread.currentThread().getContextClassLoader());
        Map<String, Object> text = Map.of("type", "text", "text", "caption");
        Map<String, Object> image =
                Map.of(
                        "type",
                        "image",
                        "media_type",
                        "image/png",
                        "source",
                        Map.of("type", "base64", "data", "aGk="));
        List<DataContentBlock> blocks = adapter.fromPythonDataContentBlocks(List.of(text, image));
        assertThat(blocks).hasSize(2);
        assertThat(blocks.get(0)).isInstanceOf(TextBlock.class);
        assertThat(((TextBlock) blocks.get(0)).getText()).isEqualTo("caption");
        assertThat(blocks.get(1)).isEqualTo(ImageBlock.fromBase64("image/png", "aGk="));
        assertThat(adapter.fromPythonDataContentBlocks(List.of(text))).hasSize(1);
        assertThat(adapter.fromPythonDataContentBlocks(List.of())).isEmpty();
    }

    @Test
    void buildsJavaChatResultFromPythonAssistantMessage() {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(null, Thread.currentThread().getContextClassLoader());
        ChatResult response =
                adapter.fromPythonChatResult(
                        Map.of(
                                "message",
                                        Map.of(
                                                "role",
                                                "assistant",
                                                "metadata",
                                                Map.of("turn", 1),
                                                "blocks",
                                                List.of(
                                                        Map.of(
                                                                "type",
                                                                "reasoning",
                                                                "text",
                                                                "private"),
                                                        Map.of("type", "text", "text", "answer"),
                                                        Map.of(
                                                                "type",
                                                                "tool_call",
                                                                "call_id",
                                                                "provider-id",
                                                                "name",
                                                                "tool",
                                                                "input",
                                                                Map.of("x", 1)),
                                                        Map.of(
                                                                "type",
                                                                "image",
                                                                "media_type",
                                                                "image/png",
                                                                "source",
                                                                Map.of(
                                                                        "type", "base64", "data",
                                                                        "aGk=")))),
                                "response_id", "response-id",
                                "usage", Map.of("prompt_tokens", 0),
                                "finish_reason", "tool_calls",
                                "metadata", Map.of("opaque", List.of(1))));
        assertThat(response.getText()).isEqualTo("answer");
        assertThat(response.getMessage().getBlocks()).hasSize(4);
        assertThat(response.getMessage().getBlocks().get(3)).isInstanceOf(ImageBlock.class);
        assertThat(response.getToolCalls().get(0).getCallId()).isEqualTo("provider-id");
        assertThat(response.getUsage().getPromptTokens()).isZero();
        assertThat(response.getUsage().getCompletionTokens()).isNull();
        assertThat(response.getMetadata()).isEqualTo(Map.of("opaque", List.of(1)));
        assertThat(response.getResponseId()).isEqualTo("response-id");
        assertThat(response.toMap()).containsKey("message").doesNotContainKeys("blocks", "role");
    }

    @Test
    void buildsJavaChatMessageFromExtractedPythonFields() {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(null, Thread.currentThread().getContextClassLoader());
        List<Map<String, Object>> toolCalls = List.of(Map.of("id", "call-1", "type", "function"));
        Map<String, Object> extraArgs = Map.of("reasoning", "brief");

        List<Map<String, Object>> blocks =
                List.of(
                        Map.of("type", "text", "text", "hello"),
                        Map.of(
                                "type",
                                "image",
                                "media_type",
                                "image/png",
                                "source",
                                Map.of("type", "base64", "data", "aGk=")));
        ChatMessage converted =
                adapter.fromPythonChatMessage(
                        Map.of("role", "user", "blocks", blocks, "metadata", extraArgs));

        assertThat(converted.getRole()).isEqualTo(MessageRole.USER);
        assertThat(converted.getText()).isEqualTo("hello");
        assertThat(converted.getBlocks()).hasSize(2);
        assertThat(converted.getBlocks().get(1)).isInstanceOf(ImageBlock.class);
        assertThat(converted.getToolCalls()).isEmpty();
        assertThat(converted.getMetadata()).isEqualTo(extraArgs);
    }

    @Test
    void getJavaToolMetadataHidesInjectedArgsAndReturnsAnnotatedDeclaration() throws Exception {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(null, Thread.currentThread().getContextClassLoader());

        Map<String, String> metadata =
                adapter.getJavaToolMetadata(
                        JavaResourceAdapterTest.class.getName(),
                        "queryOrder",
                        List.of(
                                String.class.getName(),
                                String.class.getName(),
                                String.class.getName()),
                        List.of("request_id"));

        ObjectMapper mapper = new ObjectMapper();
        JsonNode schema = mapper.readTree(metadata.get("inputSchema"));
        assertThat(schema.get("properties").has("order_id")).isTrue();
        assertThat(schema.get("properties").has("tenant_id")).isFalse();
        assertThat(schema.get("properties").has("request_id")).isFalse();

        JsonNode injectedArgs = mapper.readTree(metadata.get("injectedArgs"));
        assertThat(injectedArgs.get("tenant_id").get("source").asText()).isEqualTo("config");
        assertThat(injectedArgs.get("tenant_id").get("key").asText()).isEqualTo("tenant.id");
    }

    @Test
    void invokeJavaToolPreservesSuccessResponseForPythonCaller() throws Exception {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(null, Thread.currentThread().getContextClassLoader());

        Map<String, Object> result =
                adapter.invokeJavaTool(
                        JavaResourceAdapterTest.class.getName(),
                        "queryOrder",
                        List.of(
                                String.class.getName(),
                                String.class.getName(),
                                String.class.getName()),
                        Map.of(
                                "order_id",
                                "order-1",
                                "tenant_id",
                                "tenant-1",
                                "request_id",
                                "request-1"));

        assertThat(result)
                .containsEntry("__flink_agents_tool_result__", "response")
                .containsEntry("success", true)
                .containsEntry(
                        "blocks",
                        List.of(Map.of("type", "text", "text", "tenant-1:request-1:order-1")))
                .containsEntry("execution_time_ms", 0L);
        assertThat(result.get("error")).isNull();
    }

    @Test
    void invokeJavaToolPreservesErrorResponseForPythonCaller() throws Exception {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(null, Thread.currentThread().getContextClassLoader());

        Map<String, Object> result =
                adapter.invokeJavaTool(
                        JavaResourceAdapterTest.class.getName(),
                        "failingTool",
                        List.of(String.class.getName()),
                        Map.of("value", "input"));

        assertThat(result)
                .containsEntry("__flink_agents_tool_result__", "response")
                .containsEntry("success", false)
                .containsEntry("error", "tool rejected input")
                .containsEntry("execution_time_ms", 0L);
        assertThat(result).doesNotContainKey("result");
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveSkillNamesForSourcesConvertsWireMapsAndDelegates() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        when(context.resolveSkillNamesForSources(anyList())).thenReturn(List.of("demo"));
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(context, Thread.currentThread().getContextClassLoader());

        List<String> resolved =
                adapter.resolveSkillNamesForSources(
                        List.of(
                                Map.<String, Object>of(
                                        "scheme", "Local", "params", Map.of("path", "/data"))));

        assertThat(resolved).containsExactly("demo");
        ArgumentCaptor<List<SkillSourceSpec>> captor = ArgumentCaptor.forClass(List.class);
        verify(context).resolveSkillNamesForSources(captor.capture());
        assertThat(captor.getValue())
                .containsExactly(new SkillSourceSpec("local", Map.of("path", "/data")));
    }

    @Test
    void resolveSkillNamesForSourcesReturnsEmptyForNullAndEmptyInput() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        when(context.resolveSkillNamesForSources(anyList())).thenReturn(List.of());
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(context, Thread.currentThread().getContextClassLoader());

        assertThat(adapter.resolveSkillNamesForSources(null)).isEmpty();
        assertThat(adapter.resolveSkillNamesForSources(List.of())).isEmpty();
    }

    @Tool(description = "Query order.")
    public static String queryOrder(
            @ToolParam(name = "order_id") String orderId,
            @ToolParam(
                            name = "tenant_id",
                            injected = true,
                            source = ToolParameterSource.CONFIG,
                            key = "tenant.id")
                    String tenantId,
            @ToolParam(name = "request_id") String requestId) {
        return tenantId + ":" + requestId + ":" + orderId;
    }

    @Tool(description = "Fail a tool call.")
    public static String failingTool(@ToolParam(name = "value") String value) {
        throw new IllegalStateException("tool rejected " + value);
    }

    @Test
    void toolBridgePreservesTypedResultBlocks() throws Exception {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(null, Thread.currentThread().getContextClassLoader());
        Map<String, Object> wire =
                adapter.invokeJavaTool(
                        JavaResourceAdapterTest.class.getName(),
                        "mediaResultTool",
                        List.of(),
                        Map.of());
        org.apache.flink.agents.api.tools.ToolResponse restored =
                org.apache.flink.agents.plan.resource.python.PythonToolResultConverter
                        .fromBridgeResult(wire);
        assertThat(restored.getBlocks()).hasSize(2);
        assertThat((byte[]) restored.getMetadata().get("internal")).containsExactly((byte) 0xff);
        assertThat(restored.toResultBlock("id").getMetadata()).isEmpty();
        assertThat(restored.getBlocks().get(1)).isInstanceOf(ImageBlock.class);
        assertThat(restored.toResultBlock("id").getText()).isEqualTo("visible");
    }

    @Test
    void formatPromptMessagesResolvesTheRoleInJava() {
        // The context stays unstubbed on purpose: formatting must use the prompt
        // the caller passes, not look it up again by name.
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(
                        mock(ResourceContext.class),
                        Thread.currentThread().getContextClassLoader());

        List<Map<String, Object>> messages =
                adapter.formatPromptMessages(
                        Prompt.fromText("Can you please calculate the sum of {a} and {b}?"),
                        "user",
                        Map.of("a", "3", "b", "4"));

        // Flattened for the bridge: the Python side validates these maps into
        // ChatMessage without resolving a Java class by name.
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).containsEntry("role", "user");
        assertThat(messages.get(0).get("blocks").toString()).contains("sum of 3 and 4");
    }

    @Test
    void formatPromptMessagesKeepsTheRolesOfAMessageTemplate() {
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(
                        mock(ResourceContext.class),
                        Thread.currentThread().getContextClassLoader());
        Prompt prompt =
                Prompt.fromMessages(
                        List.of(
                                new ChatMessage(MessageRole.SYSTEM, "You are {role}"),
                                new ChatMessage(MessageRole.USER, "Sum {a} and {b}")));

        List<Map<String, Object>> messages =
                adapter.formatPromptMessages(
                        prompt, "user", Map.of("role", "a tutor", "a", "3", "b", "4"));

        // A message template keeps its own roles; the argument role only applies
        // to text templates.
        assertThat(messages)
                .extracting(message -> message.get("role"))
                .containsExactly("system", "user");
    }

    @Test
    void invokeResourceToolRunsTheJavaOwnedToolForPythonCallers() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        org.apache.flink.agents.api.tools.Tool tool =
                mock(org.apache.flink.agents.api.tools.Tool.class);
        when(context.getResource("add", ResourceType.TOOL)).thenReturn(tool);
        when(tool.call(org.mockito.ArgumentMatchers.any()))
                .thenReturn(org.apache.flink.agents.api.tools.ToolResponse.text("3", 5, "add"));
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(context, Thread.currentThread().getContextClassLoader());

        Map<String, Object> result =
                adapter.invokeResourceTool("add", ResourceType.TOOL.getValue(), Map.of("a", 1));

        assertThat(result)
                .containsEntry("__flink_agents_tool_result__", "response")
                .containsEntry("success", true)
                .containsEntry("tool_name", "add")
                .containsEntry("execution_time_ms", 5L)
                .containsEntry("blocks", List.of(Map.of("type", "text", "text", "3")));
        ArgumentCaptor<org.apache.flink.agents.api.tools.ToolParameters> parameters =
                ArgumentCaptor.forClass(org.apache.flink.agents.api.tools.ToolParameters.class);
        verify(tool).call(parameters.capture());
        assertThat(parameters.getValue().getParameter("a")).isEqualTo(1);
    }

    @Test
    void invokeResourceToolRejectsANonToolResource() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        when(context.getResource("ask_sum", ResourceType.PROMPT)).thenReturn(mock(Resource.class));
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(context, Thread.currentThread().getContextClassLoader());

        assertThatThrownBy(
                        () ->
                                adapter.invokeResourceTool(
                                        "ask_sum", ResourceType.PROMPT.getValue(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a tool");
    }

    @Test
    void listMCPServerToolsReturnsFlattenedMetadata() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        FunctionTool tool = mock(FunctionTool.class);
        when(tool.getMetadata())
                .thenReturn(new ToolMetadata("add", "Add two numbers", "{\"type\":\"object\"}"));
        when(context.getResource("java_mcp", ResourceType.MCP_SERVER))
                .thenReturn(new FakeMcpServer(List.of(tool)));
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(context, Thread.currentThread().getContextClassLoader());

        List<Map<String, Object>> listed = adapter.listMCPServerTools("java_mcp");

        // Flattened for the bridge: the Python wrapper registers this metadata and
        // executes the tool later through invokeResourceTool, by resource name.
        assertThat(listed)
                .containsExactly(
                        Map.of(
                                "name",
                                "add",
                                "description",
                                "Add two numbers",
                                "input_schema",
                                "{\"type\":\"object\"}"));
    }

    @Test
    void listMCPServerPromptsReturnsFlattenedMetadata() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        when(context.getResource("java_mcp", ResourceType.MCP_SERVER))
                .thenReturn(new FakeMcpServer(List.of()));
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(context, Thread.currentThread().getContextClassLoader());

        assertThat(adapter.listMCPServerPrompts("java_mcp"))
                .containsExactly(Map.of("name", "ask_sum", "description", "Ask for a sum"));
    }

    @Test
    void listMCPServerResourcesSurfacesTheServerFailure() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        when(context.getResource("java_mcp", ResourceType.MCP_SERVER))
                .thenReturn(
                        new FakeMcpServer(List.of()) {
                            @Override
                            public List<FunctionTool> listTools() {
                                throw new IllegalStateException("server is unreachable");
                            }
                        });
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(context, Thread.currentThread().getContextClassLoader());

        // The cause crosses instead of the reflection wrapper, so the Python
        // startup error names the unreachable server rather than an invoke failure.
        assertThatThrownBy(() -> adapter.listMCPServerTools("java_mcp"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("server is unreachable");
    }

    @Test
    void listMCPServerPromptsSurfacesThePromptFailure() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        when(context.getResource("java_mcp", ResourceType.MCP_SERVER))
                .thenReturn(
                        new FakeMcpServer(List.of()) {
                            @Override
                            public List<FakeMcpPrompt> listPrompts() {
                                return List.of(
                                        new FakeMcpPrompt() {
                                            @Override
                                            public String getName() {
                                                throw new IllegalStateException(
                                                        "prompt getter failed");
                                            }
                                        });
                            }
                        });
        JavaResourceAdapter adapter =
                new JavaResourceAdapter(context, Thread.currentThread().getContextClassLoader());

        // The accessor failure crosses unwrapped too, so a prompt that cannot be
        // read is not reported as a reflection problem.
        assertThatThrownBy(() -> adapter.listMCPServerPrompts("java_mcp"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("prompt getter failed");
    }

    /**
     * Stand-in for a Java MCP prompt. This module does not depend on the MCP classes, so the
     * adapter reaches the prompt accessors reflectively.
     */
    public static class FakeMcpPrompt {
        public String getName() {
            return "ask_sum";
        }

        public String getDescription() {
            return "Ask for a sum";
        }
    }

    /** Stand-in for a Java MCP server, exposing only the entry points the bridge calls. */
    public static class FakeMcpServer extends Resource {
        private final List<FunctionTool> tools;

        FakeMcpServer(List<FunctionTool> tools) {
            this.tools = tools;
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.MCP_SERVER;
        }

        public List<FunctionTool> listTools() {
            return tools;
        }

        public List<FakeMcpPrompt> listPrompts() {
            return List.of(new FakeMcpPrompt());
        }
    }

    @Tool(description = "Return explicit media content.")
    public static org.apache.flink.agents.api.tools.ToolResponse mediaResultTool() {
        return org.apache.flink.agents.api.tools.ToolResponse.success(
                        List.of(
                                new org.apache.flink.agents.api.chat.messages.TextBlock("visible"),
                                ImageBlock.fromBase64("image/png", "aGk=")))
                .withMetadata(Map.of("internal", new byte[] {(byte) 0xff}));
    }
}
