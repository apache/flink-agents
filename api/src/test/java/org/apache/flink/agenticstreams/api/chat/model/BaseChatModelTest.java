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

package org.apache.flink.agenticstreams.api.chat.model;

import org.apache.flink.agenticstreams.api.agents.OutputSchema;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test cases for BaseChatModel class, Tests chat model functionality, prompt processing, and
 * response generation.
 */
class BaseChatModelTest {
    private static class StubTool extends Tool {
        StubTool(String name, String description, String inputSchema) {
            super(new ToolMetadata("_subagent_" + name, description, inputSchema));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            throw new UnsupportedOperationException();
        }
    }

    private TestChatModel chatModel;
    private Prompt simplePrompt;
    private Prompt conversationPrompt;

    /** Test implementation of BaseChatModel for testing purposes. */
    private static class TestChatModel extends TestingChatSetup {
        private String responsePrefix = "Test Response: ";

        public TestChatModel(ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }

        @Override
        public ChatResult chat(ChatRequest request) {
            List<ChatMessage> messages = request.getMessages();

            // Simple test implementation that echoes the last user message

            String lastUserContent = "";
            for (ChatMessage message : messages) {
                if (message.getRole() == MessageRole.USER) {
                    lastUserContent = message.getText();
                }
            }

            if (lastUserContent.isEmpty()) {
                lastUserContent = "No user message found";
            }

            return new ChatResult(
                    ChatMessage.assistant(
                            List.of(new TextBlock(responsePrefix + lastUserContent))));
        }

        public void setResponsePrefix(String prefix) {
            this.responsePrefix = prefix;
        }
    }

    @BeforeEach
    void setUp() {
        chatModel =
                new TestChatModel(
                        new ResourceDescriptor(
                                TestChatModel.class.getName(), Map.of("connection", "test")),
                        null);

        // Create simple prompt
        simplePrompt = Prompt.fromText("You are a helpful assistant. User says: {user_input}");

        // Create conversation prompt
        List<ChatMessage> conversationTemplate =
                Arrays.asList(
                        new ChatMessage(MessageRole.SYSTEM, "You are a helpful AI assistant."),
                        new ChatMessage(MessageRole.USER, "{user_message}"));
        conversationPrompt = Prompt.fromMessages(conversationTemplate);
    }

    @Test
    @DisplayName("Test ChatModel resource type")
    void testChatModelResourceType() {
        assertEquals(ResourceType.CHAT_MODEL, chatModel.getResourceType());
    }

    @Test
    @DisplayName("Test basic chat functionality")
    void testBasicChat() {
        Map<String, String> variables = new HashMap<>();
        variables.put("user_input", "Hello, how are you?");

        // Format the prompt with variables
        Prompt formattedPrompt =
                Prompt.fromMessages(simplePrompt.formatMessages(MessageRole.SYSTEM, variables));

        ChatResult response =
                chatModel.chat(
                        ChatRequest.builder()
                                .messages(
                                        formattedPrompt.formatMessages(
                                                MessageRole.USER, new HashMap<>()))
                                .build());

        assertNotNull(response);
        assertFalse(response.getMessage().getBlocks().isEmpty());
        assertTrue(response.getText().contains("Test Response:"));
    }

    @Test
    @DisplayName("Test chat with conversation prompt")
    void testChatWithConversationPrompt() {
        Map<String, String> variables = new HashMap<>();
        variables.put("user_message", "What's the weather like?");

        Prompt formattedPrompt =
                Prompt.fromMessages(
                        conversationPrompt.formatMessages(MessageRole.SYSTEM, variables));

        ChatResult response =
                chatModel.chat(
                        ChatRequest.builder()
                                .messages(
                                        formattedPrompt.formatMessages(
                                                MessageRole.USER, new HashMap<>()))
                                .build());

        assertNotNull(response);
        assertFalse(response.getMessage().getBlocks().isEmpty());
        assertTrue(response.getText().contains("What's the weather like?"));
    }

    @Test
    @DisplayName("Test chat with empty prompt")
    void testChatWithEmptyPrompt() {
        Prompt emptyPrompt = Prompt.fromText("");

        ChatResult response =
                chatModel.chat(
                        ChatRequest.builder()
                                .messages(
                                        emptyPrompt.formatMessages(
                                                MessageRole.USER, new HashMap<>()))
                                .build());

        assertNotNull(response);
        assertFalse(response.getMessage().getBlocks().isEmpty());
        assertTrue(response.getText().contains("No user message found"));
    }

    @Test
    @DisplayName("Test chat with multiple user messages")
    void testChatWithMultipleUserMessages() {
        List<ChatMessage> multipleMessages =
                Arrays.asList(
                        new ChatMessage(MessageRole.SYSTEM, "You are a helpful assistant."),
                        new ChatMessage(MessageRole.USER, "First message"),
                        new ChatMessage(MessageRole.ASSISTANT, "I understand"),
                        new ChatMessage(
                                MessageRole.USER, "Second message - this should be the response"));

        Prompt multiPrompt = Prompt.fromMessages(multipleMessages);

        ChatResult response =
                chatModel.chat(
                        ChatRequest.builder()
                                .messages(
                                        multiPrompt.formatMessages(
                                                MessageRole.USER, new HashMap<>()))
                                .build());

        assertNotNull(response);
        assertTrue(response.getText().contains("Second message - this should be the response"));
    }

    @Test
    @DisplayName("Test chat model configuration")
    void testChatModelConfiguration() {
        chatModel.setResponsePrefix("Custom Response: ");

        Map<String, String> variables = new HashMap<>();
        variables.put("user_input", "Test message");

        Prompt formattedPrompt =
                Prompt.fromMessages(simplePrompt.formatMessages(MessageRole.SYSTEM, variables));

        ChatResult response =
                chatModel.chat(
                        ChatRequest.builder()
                                .messages(
                                        formattedPrompt.formatMessages(
                                                MessageRole.USER, new HashMap<>()))
                                .build());

        assertTrue(response.getText().startsWith("Custom Response:"));
    }

    @Test
    @DisplayName("Test chat with system-only prompt")
    void testChatWithSystemOnlyPrompt() {
        Prompt systemOnlyPrompt =
                Prompt.fromMessages(
                        Arrays.asList(
                                new ChatMessage(MessageRole.SYSTEM, "System instruction only")));

        ChatResult response =
                chatModel.chat(
                        ChatRequest.builder()
                                .messages(
                                        systemOnlyPrompt.formatMessages(
                                                MessageRole.USER, new HashMap<>()))
                                .build());

        assertNotNull(response);
        assertFalse(response.getMessage().getBlocks().isEmpty());
        assertTrue(response.getText().contains("No user message found"));
    }

    @Test
    @DisplayName("Test chat response format")
    void testChatResponseFormat() {
        Map<String, String> variables = new HashMap<>();
        variables.put("user_input", "Format test");

        Prompt formattedPrompt =
                Prompt.fromMessages(simplePrompt.formatMessages(MessageRole.SYSTEM, variables));

        ChatResult response =
                chatModel.chat(
                        ChatRequest.builder()
                                .messages(
                                        formattedPrompt.formatMessages(
                                                MessageRole.USER, new HashMap<>()))
                                .build());

        // Verify response structure
        assertNotNull(response.getMessage().getBlocks());
        assertNotNull(response.getText());
        assertNotNull(response.getToolCalls());
        assertNotNull(response.getMetadata());
        assertTrue(response.getText().length() > 0);
    }

    /** Connection that captures the messages passed to it for assertions. */
    private static class RecordingConnection extends BaseChatModelConnection {
        List<ChatMessage> capturedMessages;
        Map<String, Object> capturedModelParams;

        RecordingConnection() {
            super(
                    new ResourceDescriptor(
                            RecordingConnection.class.getName(), Collections.emptyMap()),
                    null);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
            this.capturedMessages = new ArrayList<>(messages);
            this.capturedModelParams = new HashMap<>(modelParams);
            return new ChatResult(ChatMessage.assistant(List.of(new TextBlock("ok"))));
        }
    }

    /**
     * Connection that answers the native structured-output query with a configured value and
     * records what it was asked and what the schema-carrying chat was sent.
     */
    private static class StructuredRecordingConnection extends RecordingConnection {
        private final NativeStructuredOutputSupport support;
        int supportQueries;
        Object queriedSchema;
        List<Tool> queriedTools;
        Map<String, Object> queriedModelParams;
        List<Tool> capturedTools;
        Object capturedOutputSchema;

        StructuredRecordingConnection(NativeStructuredOutputSupport support) {
            this.support = support;
        }

        @Override
        protected NativeStructuredOutputSupport supportsNativeStructuredOutput(
                Object outputSchema, List<Tool> tools, Map<String, Object> modelParams) {
            supportQueries++;
            queriedSchema = outputSchema;
            queriedTools = tools;
            queriedModelParams = modelParams == null ? null : new HashMap<>(modelParams);
            return support;
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages,
                List<Tool> tools,
                Map<String, Object> modelParams,
                Object outputSchema) {
            capturedTools = new ArrayList<>(tools);
            capturedOutputSchema = outputSchema;
            return chat(messages, tools, modelParams);
        }
    }

    /** Subclass that exposes setters so we can inject the connection and prompt directly. */
    private static class RecordingChatModelSetup extends TestingChatSetup {
        private final Map<String, Object> parameters;

        RecordingChatModelSetup(BaseChatModelConnection connection, Prompt prompt) {
            this(connection, prompt, null, Map.of());
        }

        RecordingChatModelSetup(
                BaseChatModelConnection connection,
                Prompt prompt,
                @Nullable StructuredOutputStrategy strategy,
                Map<String, Object> parameters) {
            super(
                    new ResourceDescriptor(
                            RecordingChatModelSetup.class.getName(),
                            strategy == null
                                    ? Map.of("connection", "test")
                                    : Map.of(
                                            "connection",
                                            "test",
                                            "structured_output_strategy",
                                            strategy)),
                    null);
            this.connection = connection;
            this.prompt = prompt;
            this.parameters = parameters;
        }

        @Override
        public Map<String, Object> getParameters() {
            return new HashMap<>(parameters);
        }
    }

    private static final Map<String, Object> SETUP_PARAMS =
            Map.of("model", "setup-model", "temperature", 0.1);

    private static OutputSchema rowOutputSchema() {
        return new OutputSchema(
                new RowTypeInfo(
                        new TypeInformation[] {BasicTypeInfo.STRING_TYPE_INFO},
                        new String[] {"name"}));
    }

    static Stream<Arguments> strategyBySupport() {
        // A null expectation means the gate must reject the combination.
        return Stream.of(
                Arguments.of(
                        StructuredOutputStrategy.PROMPT,
                        NativeStructuredOutputSupport.INFEASIBLE,
                        false),
                Arguments.of(
                        StructuredOutputStrategy.PROMPT,
                        NativeStructuredOutputSupport.FEASIBLE,
                        false),
                Arguments.of(
                        StructuredOutputStrategy.PROMPT,
                        NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
                        false),
                Arguments.of(
                        StructuredOutputStrategy.AUTO,
                        NativeStructuredOutputSupport.INFEASIBLE,
                        false),
                Arguments.of(
                        StructuredOutputStrategy.AUTO,
                        NativeStructuredOutputSupport.FEASIBLE,
                        false),
                Arguments.of(
                        StructuredOutputStrategy.AUTO,
                        NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
                        true),
                Arguments.of(
                        StructuredOutputStrategy.NATIVE,
                        NativeStructuredOutputSupport.INFEASIBLE,
                        null),
                Arguments.of(
                        StructuredOutputStrategy.NATIVE,
                        NativeStructuredOutputSupport.FEASIBLE,
                        true),
                Arguments.of(
                        StructuredOutputStrategy.NATIVE,
                        NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
                        true));
    }

    @ParameterizedTest(name = "{0} with {1} -> {2}")
    @MethodSource("strategyBySupport")
    @DisplayName(
            "Gate resolves the strategy against the connection's answer for a toolless request")
    void testWillApplyNativeStructuredOutputResolvesStrategy(
            StructuredOutputStrategy strategy,
            NativeStructuredOutputSupport support,
            Boolean expected) {
        StructuredRecordingConnection connection = new StructuredRecordingConnection(support);
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(connection, null, strategy, SETUP_PARAMS);
        setup.getTools().add(new StubTool("helper", "help", "{\"type\":\"object\"}"));

        if (expected == null) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> setup.willApplyNativeStructuredOutput(String.class));
        } else {
            assertEquals(expected, setup.willApplyNativeStructuredOutput(String.class));
        }

        // The question concerns a request carrying this schema, the setup's own parameters, and no
        // tools even when the setup binds some.
        assertEquals(1, connection.supportQueries);
        assertSame(String.class, connection.queriedSchema);
        assertTrue(connection.queriedTools.isEmpty());
        assertEquals(SETUP_PARAMS, connection.queriedModelParams);
    }

    @Test
    @DisplayName("Gate answers false for a null schema under every strategy without asking")
    void testWillApplyNativeStructuredOutputFalseForNullSchema() {
        for (StructuredOutputStrategy strategy : StructuredOutputStrategy.values()) {
            StructuredRecordingConnection connection =
                    new StructuredRecordingConnection(
                            NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
            RecordingChatModelSetup setup =
                    new RecordingChatModelSetup(connection, null, strategy, SETUP_PARAMS);

            assertFalse(setup.willApplyNativeStructuredOutput(null), strategy.name());
            assertEquals(0, connection.supportQueries, strategy.name());
        }
    }

    static Stream<Arguments> schemaDescriptions() {
        OutputSchema rowSchema = rowOutputSchema();
        return Stream.of(
                Arguments.of(String.class, String.class.getName()),
                // The wrapper's toString names no schema, so the inner type is what names it.
                Arguments.of(rowSchema, rowSchema.getSchema().toString()));
    }

    @ParameterizedTest
    @MethodSource("schemaDescriptions")
    @DisplayName("NATIVE on an infeasible schema names the connection and the schema")
    void testWillApplyNativeStructuredOutputInfeasibleMessage(
            Object schema, String expectedDescription) {
        StructuredRecordingConnection connection =
                new StructuredRecordingConnection(NativeStructuredOutputSupport.INFEASIBLE);
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection, null, StructuredOutputStrategy.NATIVE, SETUP_PARAMS);

        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> setup.willApplyNativeStructuredOutput(schema));

        assertTrue(
                e.getMessage().contains(StructuredRecordingConnection.class.getName()),
                e.getMessage());
        assertTrue(e.getMessage().contains(expectedDescription), e.getMessage());
    }

    @ParameterizedTest
    @EnumSource(StructuredOutputStrategy.class)
    @DisplayName("Gate requires a bound connection for a schema under every strategy")
    void testWillApplyNativeStructuredOutputRequiresOpen(StructuredOutputStrategy strategy) {
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(null, null, strategy, SETUP_PARAMS);

        NullPointerException e =
                assertThrows(
                        NullPointerException.class,
                        () -> setup.willApplyNativeStructuredOutput(String.class));
        assertTrue(e.getMessage().contains("open()"), e.getMessage());
        assertTrue(e.getMessage().contains("willApplyNativeStructuredOutput()"), e.getMessage());
    }

    @ParameterizedTest
    @EnumSource(StructuredOutputStrategy.class)
    @DisplayName("Gate answers false for a null schema when no connection is bound")
    void testWillApplyNativeStructuredOutputNullSchemaWithoutConnection(
            StructuredOutputStrategy strategy) {
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(null, null, strategy, SETUP_PARAMS);

        assertFalse(setup.willApplyNativeStructuredOutput(null));
    }

    @Test
    @DisplayName("Explicit chat() requires open()")
    void testExplicitChatRequiresOpen() {
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        null, null, StructuredOutputStrategy.AUTO, SETUP_PARAMS);

        NullPointerException e =
                assertThrows(
                        NullPointerException.class,
                        () ->
                                setup.chat(
                                        ChatRequest.builder()
                                                .messages(
                                                        List.of(
                                                                new ChatMessage(
                                                                        MessageRole.USER, "hi")))
                                                .promptArgs(null)
                                                .tools(List.of())
                                                .outputSchema(String.class)
                                                .build()));
        assertTrue(e.getMessage().contains("open()"), e.getMessage());
    }

    @Test
    @DisplayName("Prepared messages with explicit tools skip the bound prompt, skills and tools")
    void testExplicitChatSendsMessagesAndToolsAsGiven() {
        StructuredRecordingConnection connection =
                new StructuredRecordingConnection(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection,
                        Prompt.fromText("Bound prompt"),
                        StructuredOutputStrategy.AUTO,
                        SETUP_PARAMS);
        setup.skillDiscoveryPrompt = "Available skills";
        setup.getTools().add(new StubTool("bound", "help", "{\"type\":\"object\"}"));
        Tool given = new StubTool("given", "help", "{\"type\":\"object\"}");
        List<ChatMessage> messages = List.of(new ChatMessage(MessageRole.USER, "hi"));

        setup.chat(
                ChatRequest.builder()
                        .messages(messages)
                        .promptArgs(null)
                        .tools(List.of(given))
                        .outputSchema(String.class)
                        .build());

        assertEquals(messages, connection.capturedMessages);
        assertEquals(List.of(given), connection.capturedTools);
        assertSame(String.class, connection.capturedOutputSchema);
    }

    @Test
    @DisplayName("Explicit chat() merges per-call parameters over the setup's parameters")
    void testExplicitChatMergesModelParams() {
        StructuredRecordingConnection connection =
                new StructuredRecordingConnection(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection, null, StructuredOutputStrategy.AUTO, SETUP_PARAMS);
        List<ChatMessage> messages = List.of(new ChatMessage(MessageRole.USER, "hi"));

        setup.chat(
                ChatRequest.builder()
                        .messages(messages)
                        .promptArgs(null)
                        .tools(List.of())
                        .modelParams(Map.of("temperature", 0.9))
                        .outputSchema(String.class)
                        .build());
        assertEquals(
                Map.of("model", "setup-model", "temperature", 0.9), connection.capturedModelParams);

        setup.chat(
                ChatRequest.builder()
                        .messages(messages)
                        .promptArgs(null)
                        .tools(List.of())
                        .outputSchema(String.class)
                        .build());
        assertEquals(SETUP_PARAMS, connection.capturedModelParams);
    }

    @Test
    @DisplayName("Explicit chat() with a null schema sends the connection an unconstrained request")
    void testExplicitChatWithNullSchemaSendsUnconstrainedRequest() {
        StructuredRecordingConnection connection =
                new StructuredRecordingConnection(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection, null, StructuredOutputStrategy.AUTO, SETUP_PARAMS);
        List<ChatMessage> messages = List.of(new ChatMessage(MessageRole.USER, "hi"));

        setup.chat(
                ChatRequest.builder().messages(messages).promptArgs(null).tools(List.of()).build());

        assertEquals(messages, connection.capturedMessages);
        // The schema-carrying connection overload records its tools; it was not reached.
        assertNull(connection.capturedTools);
    }

    @Test
    void explicitEmptyToolsDropToolOnlyParamsWithoutSchema() {
        RecordingConnection connection = new RecordingConnection();
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(connection, null, null, paramsWithToolChoice());
        setup.chat(
                ChatRequest.builder()
                        .messages(List.of(ChatMessage.user("finish")))
                        .promptArgs(null)
                        .tools(List.of())
                        .modelParams(Map.of("temperature", 0.2, "tool_choice", "required"))
                        .build());
        assertEquals(
                Map.of("model", "setup-model", "temperature", 0.2, "top_p", 0.5),
                connection.capturedModelParams);
    }

    /** Setup parameters carrying tool-only keys at the top level. */
    private static Map<String, Object> paramsWithToolChoice() {
        Map<String, Object> params = new HashMap<>();
        params.put("model", "setup-model");
        params.put("tool_choice", "auto");
        params.put("tool_choice_option", "auto");
        params.put("parallel_tool_calls", true);
        params.put("top_p", 0.5);
        return params;
    }

    @Test
    @DisplayName(
            "Explicit chat() with a schema and no tools omits tool-only parameters without"
                    + " mutating the setup's parameters")
    void testExplicitChatWithSchemaAndNoToolsOmitsToolOnlyParams() {
        StructuredRecordingConnection connection =
                new StructuredRecordingConnection(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        Map<String, Object> setupParams = paramsWithToolChoice();
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection, null, StructuredOutputStrategy.AUTO, setupParams);

        setup.chat(
                ChatRequest.builder()
                        .messages(List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .promptArgs(null)
                        .tools(List.of())
                        .outputSchema(String.class)
                        .build());

        assertEquals(Map.of("model", "setup-model", "top_p", 0.5), connection.capturedModelParams);
        assertEquals(paramsWithToolChoice(), setupParams);
    }

    @Test
    @DisplayName("Plain chat() without tools omits tool-only parameters")
    void testPlainChatWithoutToolsOmitsToolOnlyParams() {
        StructuredRecordingConnection connection =
                new StructuredRecordingConnection(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection, null, StructuredOutputStrategy.AUTO, paramsWithToolChoice());

        setup.chat(
                ChatRequest.builder()
                        .messages(List.of(ChatMessage.user("hi")))
                        .modelParams(Map.of("temperature", 0.2, "tool_choice", "required"))
                        .build());

        assertEquals(
                Map.of("model", "setup-model", "temperature", 0.2, "top_p", 0.5),
                connection.capturedModelParams);
    }

    @Test
    @DisplayName("Explicit chat() with a schema and tools keeps tool-only parameters")
    void testExplicitChatWithSchemaAndToolsKeepsToolOnlyParams() {
        StructuredRecordingConnection connection =
                new StructuredRecordingConnection(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection, null, StructuredOutputStrategy.AUTO, paramsWithToolChoice());
        Tool tool = new StubTool("given", "help", "{\"type\":\"object\"}");

        setup.chat(
                ChatRequest.builder()
                        .messages(List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .promptArgs(null)
                        .tools(List.of(tool))
                        .outputSchema(String.class)
                        .build());

        assertEquals(paramsWithToolChoice(), connection.capturedModelParams);
    }

    @Test
    @DisplayName("Gate asks the connection with the tool-only parameters omitted")
    void testWillApplyNativeStructuredOutputQueriesWithoutToolOnlyParams() {
        StructuredRecordingConnection connection =
                new StructuredRecordingConnection(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection, null, StructuredOutputStrategy.AUTO, paramsWithToolChoice());

        setup.willApplyNativeStructuredOutput(
                String.class, Map.of("model", "fast", "temperature", 0.1));
        assertEquals(
                Map.of("model", "fast", "temperature", 0.1, "top_p", 0.5),
                connection.queriedModelParams);

        setup.willApplyNativeStructuredOutput(String.class);
        assertEquals(Map.of("model", "setup-model", "top_p", 0.5), connection.queriedModelParams);
    }

    @Test
    @DisplayName("chat() sends the prepared request and the bound tools" + " to the connection")
    void testChatSendsPreparedRequestAndBoundToolsToConnection() {
        List<Tool> sentTools = new ArrayList<>();
        RecordingConnection connection =
                new RecordingConnection() {
                    @Override
                    public ChatResult chat(
                            List<ChatMessage> messages,
                            List<Tool> tools,
                            Map<String, Object> modelParams) {
                        sentTools.addAll(tools);
                        return super.chat(messages, tools, modelParams);
                    }
                };
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection,
                        Prompt.fromMessages(
                                List.of(
                                        new ChatMessage(MessageRole.SYSTEM, "You are terse."),
                                        new ChatMessage(MessageRole.USER, "Task: {task}"))),
                        StructuredOutputStrategy.AUTO,
                        SETUP_PARAMS);
        setup.skillDiscoveryPrompt = "Available skills";
        Tool bound = new StubTool("bound", "help", "{\"type\":\"object\"}");
        setup.getTools().add(bound);
        Map<String, Object> modelParams = Map.of("temperature", 0.9, "tool_choice", "required");

        setup.chat(
                ChatRequest.builder()
                        .messages(List.of(new ChatMessage(MessageRole.USER, "")))
                        .promptArgs(Map.of("task", 7))
                        .modelParams(modelParams)
                        .build());

        assertEquals(
                List.of(
                        new ChatMessage(MessageRole.SYSTEM, "You are terse."),
                        new ChatMessage(MessageRole.SYSTEM, "Available skills"),
                        new ChatMessage(MessageRole.USER, "Task: 7")),
                connection.capturedMessages);
        assertEquals(List.of(bound), sentTools);
        Map<String, Object> expected = new HashMap<>(SETUP_PARAMS);
        expected.putAll(modelParams);
        assertEquals(expected, connection.capturedModelParams);
    }

    @Test
    void promptRenderingAndToolBindingAreIndependent() {
        RecordingConnection connection = new RecordingConnection();
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection,
                        Prompt.fromMessages(List.of(ChatMessage.system("Task: {task}"))));
        setup.skillDiscoveryPrompt = "skills";
        List<ChatMessage> history = List.of(ChatMessage.user("hi"));
        setup.chat(ChatRequest.builder().messages(history).tools(List.of()).build());
        assertThat(connection.capturedMessages)
                .extracting(ChatMessage::getText)
                .containsExactly("Task: {task}", "hi");

        setup.chat(
                ChatRequest.builder()
                        .messages(history)
                        .promptArgs(Map.of("task", "review"))
                        .tools(List.of())
                        .schemaInstruction("schema")
                        .build());
        assertThat(connection.capturedMessages)
                .extracting(ChatMessage::getText)
                .containsExactly("Task: review", "schema", "hi");

        setup.chat(ChatRequest.builder().messages(history).promptArgs(null).build());
        assertThat(connection.capturedMessages)
                .extracting(ChatMessage::getText)
                .containsExactly("skills", "hi");
    }

    @Test
    void preparedChatInsertsInstructionsBeforeUserOnlyPromptWithoutChangingIt() {
        RecordingConnection connection = new RecordingConnection();
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(
                        connection, Prompt.fromMessages(List.of(ChatMessage.user("Task: {task}"))));
        setup.skillDiscoveryPrompt = "skills";
        List<ChatMessage> rendered = setup.renderPrompt(List.of(), Map.of("task", "review"));
        ChatMessage task = ChatMessage.user("Task: review");

        setup.chat(
                ChatRequest.builder()
                        .messages(rendered)
                        .promptArgs(null)
                        .schemaInstruction("schema")
                        .build());
        assertEquals(
                List.of(ChatMessage.system("schema"), ChatMessage.system("skills"), task),
                connection.capturedMessages);

        setup.chat(ChatRequest.builder().messages(rendered).promptArgs(null).build());
        assertEquals(List.of(ChatMessage.system("skills"), task), connection.capturedMessages);
        assertEquals(List.of(task), rendered);
    }

    @Test
    @DisplayName("chat() fills prompt template from promptArgs parameter")
    void testChatFillsTemplateFromPromptArgsParameter() {
        RecordingConnection connection = new RecordingConnection();
        Prompt prompt = Prompt.fromText("Task: {key}");
        RecordingChatModelSetup setup = new RecordingChatModelSetup(connection, prompt);

        setup.chat(
                ChatRequest.builder()
                        .messages(Collections.emptyList())
                        .promptArgs(Map.of("key", "value"))
                        .build());

        assertNotNull(connection.capturedMessages);
        assertEquals(1, connection.capturedMessages.size());
        assertEquals("Task: value", connection.capturedMessages.get(0).getText());
    }

    @Test
    @DisplayName("chat() does not read template vars from ChatMessage.extraArgs")
    void testChatDoesNotReadTemplateVarsFromExtraArgs() {
        RecordingConnection connection = new RecordingConnection();
        Prompt prompt = Prompt.fromText("Task: {key}");
        RecordingChatModelSetup setup = new RecordingChatModelSetup(connection, prompt);

        ChatMessage userMessage = ChatMessage.user("hello").withMetadata(Map.of("key", "value"));
        setup.chat(ChatRequest.builder().messages(List.of(userMessage)).build());

        assertNotNull(connection.capturedMessages);
        assertEquals(2, connection.capturedMessages.size());
        assertEquals("Task: {key}", connection.capturedMessages.get(0).getText());
        assertEquals("hello", connection.capturedMessages.get(1).getText());
    }

    @Test
    @DisplayName("chat() re-fills prompt template on subsequent invocations when args supplied")
    void testChatRefillsTemplateOnSubsequentInvocations() {
        RecordingConnection connection = new RecordingConnection();
        Prompt prompt = Prompt.fromText("Task: {key}");
        RecordingChatModelSetup setup = new RecordingChatModelSetup(connection, prompt);

        setup.chat(
                ChatRequest.builder()
                        .messages(Collections.emptyList())
                        .promptArgs(Map.of("key", "v1"))
                        .build());
        assertNotNull(connection.capturedMessages);
        assertEquals(1, connection.capturedMessages.size());
        assertEquals("Task: v1", connection.capturedMessages.get(0).getText());

        ChatMessage toolResponse =
                ChatMessage.tool(
                        new ToolResultBlock(
                                "call", List.of(new TextBlock("tool result {key}")), false));
        setup.chat(
                ChatRequest.builder()
                        .messages(List.of(toolResponse))
                        .promptArgs(Map.of("key", "v1"))
                        .build());
        assertEquals(2, connection.capturedMessages.size());
        assertEquals("Task: v1", connection.capturedMessages.get(0).getText());
        assertEquals(
                "tool result {key}",
                ((ToolResultBlock) connection.capturedMessages.get(1).getBlocks().get(0))
                        .getText());
    }

    @Test
    @DisplayName("Default chat() overload rejects an outputSchema it cannot translate")
    void testDefaultChatOverloadRejectsOutputSchema() {
        RecordingConnection connection = new RecordingConnection();

        // Dropping the schema instead would return an unconstrained response that the
        // caller has no way to tell apart from a schema-conforming one.
        assertThrows(
                UnsupportedOperationException.class,
                () ->
                        connection.chat(
                                List.of(new ChatMessage(MessageRole.USER, "hi")),
                                List.of(),
                                new HashMap<>(),
                                new Object()));

        // The rejection has to precede the delegation: a delegate-then-throw ordering
        // would still issue a real provider request before failing.
        assertNull(connection.capturedMessages);
    }

    @Test
    @DisplayName("Default chat() overload delegates to the 3-arg chat() for a null outputSchema")
    void testDefaultChatOverloadDelegatesForNullOutputSchema() {
        RecordingConnection connection = new RecordingConnection();
        Map<String, Object> modelParams = new HashMap<>();
        modelParams.put("temperature", 0.5);

        ChatResult response =
                connection.chat(
                        List.of(new ChatMessage(MessageRole.USER, "hi")),
                        List.of(),
                        modelParams,
                        null);

        // The 3-arg chat() ran (it is what produces "ok") and the overload added nothing
        // to modelParams that could travel on to a provider SDK request.
        assertEquals("ok", response.getText());
        assertEquals(Map.of("temperature", 0.5), connection.capturedModelParams);
    }

    @Test
    @DisplayName("Default query reports every request infeasible")
    void testDefaultQueryIsInfeasible() {
        RecordingConnection connection = new RecordingConnection();
        Map<String, Object> modelParams = new HashMap<>();
        modelParams.put("model", "gpt-4o");

        // Both forms a schema arrives in: a POJO class, and a wrapper a connection would have
        // to unwrap before it could translate anything.
        assertEquals(
                NativeStructuredOutputSupport.INFEASIBLE,
                connection.supportsNativeStructuredOutput(String.class, List.of(), modelParams));
        assertEquals(
                NativeStructuredOutputSupport.INFEASIBLE,
                connection.supportsNativeStructuredOutput(
                        new OutputSchema(
                                new RowTypeInfo(
                                        new TypeInformation[] {BasicTypeInfo.STRING_TYPE_INFO},
                                        new String[] {"name"})),
                        List.of(),
                        modelParams));
    }

    @Test
    @DisplayName("Query accepts a null schema, tools and parameters without raising")
    void testDefaultQueryAcceptsNullInputs() {
        RecordingConnection connection = new RecordingConnection();

        // An unconstrained request is an ordinary input to ask about, not a misuse. A request
        // binding no tools may carry a null list, and a builder handed null parameters asks with
        // the same null it was handed.
        assertEquals(
                NativeStructuredOutputSupport.INFEASIBLE,
                connection.supportsNativeStructuredOutput(null, List.of(), Map.of()));
        assertEquals(
                NativeStructuredOutputSupport.INFEASIBLE,
                connection.supportsNativeStructuredOutput(String.class, null, null));
    }

    @Test
    @DisplayName("Query leaves the parameters a request would be built from intact")
    void testDefaultQueryDoesNotConsumeModelParams() {
        RecordingConnection connection = new RecordingConnection();
        Map<String, Object> modelParams = new HashMap<>();
        modelParams.put("model", "gpt-4o");
        modelParams.put("temperature", 0.5);

        connection.supportsNativeStructuredOutput(String.class, List.of(), modelParams);

        // The same map goes on to build the request the answer was about, so a query that
        // took a key out of it would answer about one request and build another.
        assertEquals(Map.of("model", "gpt-4o", "temperature", 0.5), modelParams);
    }

    @Test
    @DisplayName("Structured-output strategy defaults to AUTO when the descriptor omits it")
    void testStructuredOutputStrategyDefaultsToAuto() {
        RecordingChatModelSetup setup =
                new RecordingChatModelSetup(new RecordingConnection(), null);

        assertEquals(StructuredOutputStrategy.AUTO, setup.getStructuredOutputStrategy());
    }

    @Test
    @DisplayName("Structured-output strategy rejects an explicitly null descriptor argument")
    void testStructuredOutputStrategyRejectsNullArgument() {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("connection", "test");
        arguments.put("structured_output_strategy", null);
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                new TestChatModel(
                                        new ResourceDescriptor(
                                                TestChatModel.class.getName(), arguments),
                                        null));
        assertTrue(error.getMessage().contains("structured_output_strategy"));
        assertTrue(error.getMessage().contains("explicit null"));
    }

    @Test
    @DisplayName("Structured-output strategy is read from the descriptor argument")
    void testStructuredOutputStrategyReadFromDescriptor() {
        TestChatModel model =
                new TestChatModel(
                        new ResourceDescriptor(
                                TestChatModel.class.getName(),
                                Map.of(
                                        "connection",
                                        "test",
                                        "structured_output_strategy",
                                        "native")),
                        null);

        assertEquals(StructuredOutputStrategy.NATIVE, model.getStructuredOutputStrategy());
    }

    @Test
    @DisplayName("An unrecognized structured-output strategy is rejected instead of defaulting")
    void testUnknownStructuredOutputStrategyRejected() {
        ResourceDescriptor descriptor =
                new ResourceDescriptor(
                        TestChatModel.class.getName(),
                        Map.of("connection", "test", "structured_output_strategy", "bogus"));

        assertThrows(IllegalArgumentException.class, () -> new TestChatModel(descriptor, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("A blank model is rejected when the setup is created")
    void testBlankModelRejected(String model) {
        ResourceDescriptor descriptor =
                new ResourceDescriptor(
                        TestChatModel.class.getName(),
                        Map.of("connection", "test", "model", model));

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class, () -> new TestChatModel(descriptor, null));
        assertEquals("model: value must not be blank", error.getMessage());
    }

    @Test
    @DisplayName("An omitted model is left unset rather than rejected")
    void testOmittedModelLeftUnset() {
        TestChatModel setup =
                new TestChatModel(
                        new ResourceDescriptor(
                                TestChatModel.class.getName(), Map.of("connection", "test")),
                        null);

        assertNull(setup.getModel());
    }

    @Test
    @DisplayName("AUTO resolves to native only when native is recommended")
    void testAutoStrategyResolvesToNativeOnlyWhenRecommended() {
        assertTrue(
                StructuredOutputStrategy.AUTO.resolvesToNative(
                        NativeStructuredOutputSupport.NATIVE_RECOMMENDED));
        assertFalse(
                StructuredOutputStrategy.AUTO.resolvesToNative(
                        NativeStructuredOutputSupport.FEASIBLE));
        assertFalse(
                StructuredOutputStrategy.AUTO.resolvesToNative(
                        NativeStructuredOutputSupport.INFEASIBLE));
    }

    @Test
    @DisplayName("NATIVE resolves to native whenever the request can carry the schema")
    void testNativeStrategyResolvesToNativeWhenFeasible() {
        assertTrue(
                StructuredOutputStrategy.NATIVE.resolvesToNative(
                        NativeStructuredOutputSupport.NATIVE_RECOMMENDED));
        assertTrue(
                StructuredOutputStrategy.NATIVE.resolvesToNative(
                        NativeStructuredOutputSupport.FEASIBLE));
    }

    @Test
    @DisplayName("NATIVE on an infeasible request is rejected rather than degraded")
    void testNativeStrategyRejectsInfeasibleRequest() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        StructuredOutputStrategy.NATIVE.resolvesToNative(
                                NativeStructuredOutputSupport.INFEASIBLE));
    }

    @Test
    @DisplayName("PROMPT never resolves to native")
    void testPromptStrategyNeverResolvesToNative() {
        for (NativeStructuredOutputSupport support : NativeStructuredOutputSupport.values()) {
            assertFalse(StructuredOutputStrategy.PROMPT.resolvesToNative(support));
        }
    }

    @Test
    @DisplayName("Test chat with long input")
    void testChatWithLongInput() {
        StringBuilder longInput = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            longInput.append("This is a long message part ").append(i).append(". ");
        }

        Map<String, String> variables = new HashMap<>();
        variables.put("user_input", longInput.toString());

        Prompt formattedPrompt =
                Prompt.fromMessages(simplePrompt.formatMessages(MessageRole.SYSTEM, variables));

        ChatResult response =
                chatModel.chat(
                        ChatRequest.builder()
                                .messages(
                                        formattedPrompt.formatMessages(
                                                MessageRole.USER, new HashMap<>()))
                                .build());

        assertNotNull(response);
        assertTrue(response.getText().length() > 0);
    }
}
