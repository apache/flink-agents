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
package org.apache.flink.agenticstreams.plan.resource.python;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import pemja.core.object.PyObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyList;
import static org.mockito.Mockito.anyMap;
import static org.mockito.Mockito.argThat;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class PythonChatModelSetupTest {

    @Test
    void callableNamesComeFromInitializedPythonSetup() {
        when(mockAdapter.invoke("python_java_utils.get_tool_names", mockChatModelSetup))
                .thenReturn(List.of("search", "load_skill", "_subagent_review"));
        assertThat(pythonChatModelSetup.getToolNames())
                .containsExactlyInAnyOrder("search", "load_skill", "_subagent_review");
    }

    @Mock private PythonResourceAdapter mockAdapter;

    @Mock private PyObject mockChatModelSetup;

    @Mock private ResourceDescriptor mockDescriptor;

    @Mock private ResourceContext mockGetResource;

    private PythonChatModelSetup pythonChatModelSetup;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        when(mockDescriptor.getInitialArguments()).thenReturn(Map.of("connection", "test"));
        pythonChatModelSetup =
                new PythonChatModelSetup(
                        mockAdapter, mockChatModelSetup, mockDescriptor, mockGetResource);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            mocks.close();
        }
    }

    @Test
    void testConstructor() {
        assertThat(pythonChatModelSetup).isNotNull();
        assertThat(pythonChatModelSetup.getPythonResource()).isEqualTo(mockChatModelSetup);
    }

    @Test
    void testGetPythonResourceWithNullChatModelSetup() {
        PythonChatModelSetup setupWithNullModel =
                new PythonChatModelSetup(mockAdapter, null, mockDescriptor, mockGetResource);

        Object result = setupWithNullModel.getPythonResource();

        assertThat(result).isNull();
    }

    @Test
    void testGetParameters() {
        Map<String, Object> result = pythonChatModelSetup.getParameters();

        assertThat(result).isNotNull();
        assertThat(result).isEmpty();
    }

    @Test
    void testChat() throws Exception {
        ChatMessage inputMessage = mock(ChatMessage.class);
        ChatResult outputMessage = mock(ChatResult.class);
        List<ChatMessage> messages = Collections.singletonList(inputMessage);
        Map<String, Object> promptArgs = new HashMap<>();
        promptArgs.put("input", "value");
        Map<String, Object> modelParams = new HashMap<>();
        modelParams.put("temperature", 0.7);
        modelParams.put("max_tokens", 100);

        PyObject pythonInputMessage = mock(PyObject.class);
        PyObject pythonOutputMessage = mock(PyObject.class);

        when(mockAdapter.toPythonChatMessage(inputMessage)).thenReturn(pythonInputMessage);
        when(mockAdapter.callMethod(eq(mockChatModelSetup), eq("chat"), any(Map.class)))
                .thenReturn(pythonOutputMessage);
        when(mockAdapter.fromPythonChatResult(pythonOutputMessage)).thenReturn(outputMessage);

        ChatResult result =
                pythonChatModelSetup.chat(
                        ChatRequest.builder()
                                .messages(messages)
                                .promptArgs(promptArgs)
                                .modelParams(modelParams)
                                .build());

        assertThat(result).isEqualTo(outputMessage);

        verify(mockAdapter).toPythonChatMessage(inputMessage);
        verify(mockAdapter)
                .callMethod(
                        eq(mockChatModelSetup),
                        eq("chat"),
                        argThat(
                                kwargs -> {
                                    assertThat(kwargs).containsKey("messages");
                                    assertThat(kwargs).containsKey("prompt_args");
                                    assertThat(kwargs).containsKey("temperature");
                                    assertThat(kwargs).containsKey("max_tokens");
                                    assertThat(kwargs.get("prompt_args")).isEqualTo(promptArgs);
                                    assertThat(kwargs.get("temperature")).isEqualTo(0.7);
                                    assertThat(kwargs.get("max_tokens")).isEqualTo(100);
                                    List<?> pythonMessages = (List<?>) kwargs.get("messages");
                                    assertThat(pythonMessages).hasSize(1);
                                    assertThat(pythonMessages.get(0)).isEqualTo(pythonInputMessage);
                                    return true;
                                }));
        verify(mockAdapter).fromPythonChatResult(pythonOutputMessage);
        verify(pythonInputMessage).close();
        verify(pythonOutputMessage).close();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"messages", "prompt_args", "tools", "output_schema", "schema_instruction"})
    void rejectsModelParamsThatCollideWithPythonChatArguments(String key) {
        ChatRequest request =
                ChatRequest.builder()
                        .messages(List.of(ChatMessage.user("hello")))
                        .modelParams(Map.of(key, "override"))
                        .build();

        assertThatThrownBy(() -> pythonChatModelSetup.chat(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Model parameters cannot contain " + key);
        verifyNoInteractions(mockAdapter);
    }

    @Test
    void testChatWithNullChatModelSetupThrowsException() {
        PythonChatModelSetup setupWithNullModel =
                new PythonChatModelSetup(mockAdapter, null, mockDescriptor, mockGetResource);

        ChatMessage inputMessage = mock(ChatMessage.class);
        List<ChatMessage> messages = Collections.singletonList(inputMessage);
        Map<String, Object> promptArgs = new HashMap<>();
        Map<String, Object> modelParams = new HashMap<>();

        assertThatThrownBy(
                        () ->
                                setupWithNullModel.chat(
                                        ChatRequest.builder()
                                                .messages(messages)
                                                .promptArgs(promptArgs)
                                                .modelParams(modelParams)
                                                .build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ChatModelSetup is not initialized")
                .hasMessageContaining("Cannot perform chat operation");
    }

    private PythonChatModelSetup setupWithStrategy(String strategy) {
        return new PythonChatModelSetup(
                mockAdapter,
                mockChatModelSetup,
                new ResourceDescriptor(
                        PythonChatModelSetup.class.getName(),
                        Map.of("connection", "test", "structured_output_strategy", strategy)),
                mockGetResource);
    }

    @ParameterizedTest
    @ValueSource(strings = {"original", " "})
    void openUsesResolvedPythonModelInsteadOfDescriptor(String original) throws Exception {
        when(mockAdapter.invoke("python_java_utils.get_model_name", mockChatModelSetup))
                .thenReturn("effective");
        ResourceDescriptor descriptor =
                new ResourceDescriptor(
                        "test",
                        Map.of(
                                "connection",
                                "server",
                                "model",
                                original,
                                "temperature",
                                0.3,
                                "additional_kwargs",
                                Map.of("seed", 1)));
        PythonChatModelSetup setup =
                new PythonChatModelSetup(
                        mockAdapter, mockChatModelSetup, descriptor, mockGetResource);
        setup.open();
        assertThat(setup.getModel()).isEqualTo("effective");
    }

    @Test
    void testOpenExposesPythonModelDefault() throws Exception {
        when(mockAdapter.invoke("python_java_utils.get_model_name", mockChatModelSetup))
                .thenReturn("default-chat-model");

        pythonChatModelSetup.open();

        assertThat(pythonChatModelSetup.getModel()).isEqualTo("default-chat-model");
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto", "prompt"})
    void testWillApplyNativeStructuredOutputIsFalse(String strategy) {
        // No connection is bound on this side, so the gate must answer without consulting one.
        assertThat(setupWithStrategy(strategy).willApplyNativeStructuredOutput(String.class))
                .isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto", "prompt"})
    void testOutputSchemaRejectionFromPythonSetupIsSurfaced(String strategy) {
        IllegalArgumentException rejected =
                new IllegalArgumentException("The setup does not support output_schema.");
        when(mockAdapter.callMethod(
                        mockChatModelSetup, "_validate_structured_output_request", Map.of()))
                .thenThrow(rejected);

        assertThatThrownBy(
                        () ->
                                setupWithStrategy(strategy)
                                        .willApplyNativeStructuredOutput(Map.class))
                .isSameAs(rejected);
    }

    @Test
    void testWillApplyNativeStructuredOutputRejectsNativeStrategy() {
        assertThatThrownBy(
                        () ->
                                setupWithStrategy("native")
                                        .willApplyNativeStructuredOutput(String.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bridge");
    }

    @Test
    void testWillApplyNativeStructuredOutputIsFalseForNullSchemaUnderNative() {
        assertThat(setupWithStrategy("native").willApplyNativeStructuredOutput(null)).isFalse();
    }

    @Test
    void preparesMessagesWithPythonPromptArguments() throws Exception {
        ChatMessage history = ChatMessage.user("finish");
        PyObject converted = mock(PyObject.class);
        PyObject prepared = mock(PyObject.class);
        ChatMessage result = ChatMessage.system("prepared");
        when(mockAdapter.toPythonChatMessage(history)).thenReturn(converted);
        when(mockAdapter.callMethod(
                        mockChatModelSetup,
                        "prepare_request_messages",
                        Map.of(
                                "messages",
                                List.of(converted),
                                "prompt_args",
                                Map.of("task", "answer"))))
                .thenReturn(List.of(prepared));
        when(mockAdapter.fromPythonChatMessage(prepared)).thenReturn(result);
        assertThat(
                        pythonChatModelSetup.prepareRequestMessages(
                                List.of(history), Map.of("task", "answer")))
                .containsExactly(result);
        verify(converted).close();
        verify(prepared).close();
    }

    @Test
    void explicitEmptyToolsForwardPreparedHistoryToPython() throws Exception {
        ChatMessage history = ChatMessage.user("finish");
        PyObject converted = mock(PyObject.class);
        PyObject answer = mock(PyObject.class);
        ChatResult result = new ChatResult(ChatMessage.assistant("done"));
        when(mockAdapter.toPythonChatMessage(history)).thenReturn(converted);
        Map<String, Object> kwargs = new HashMap<>();
        kwargs.put("messages", List.of(converted));
        kwargs.put("tools", List.of());
        kwargs.put("prompt_args", null);
        kwargs.put("temperature", 0.2);
        when(mockAdapter.callMethod(mockChatModelSetup, "chat", kwargs)).thenReturn(answer);
        when(mockAdapter.fromPythonChatResult(answer)).thenReturn(result);
        assertThat(
                        pythonChatModelSetup.chat(
                                ChatRequest.builder()
                                        .messages(List.of(history))
                                        .promptArgs(null)
                                        .tools(List.of())
                                        .modelParams(Map.of("temperature", 0.2))
                                        .build()))
                .isSameAs(result);
    }

    @Test
    void testExplicitChatIsRefused() {
        List<ChatMessage> messages = Collections.singletonList(mock(ChatMessage.class));

        // Native output schemas cannot cross the setup bridge.
        assertThatThrownBy(
                        () ->
                                pythonChatModelSetup.chat(
                                        ChatRequest.builder()
                                                .messages(messages)
                                                .promptArgs(null)
                                                .tools(List.of())
                                                .outputSchema(Map.of("type", "object"))
                                                .build()))
                .isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(mockAdapter);
    }

    @Test
    void testInheritanceFromBaseChatModelSetup() {
        assertThat(pythonChatModelSetup)
                .isInstanceOf(
                        org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup.class);
    }

    @Test
    void testImplementsPythonResourceWrapper() {
        assertThat(pythonChatModelSetup)
                .isInstanceOf(
                        org.apache.flink.agenticstreams.plan.resource.python.PythonResourceWrapper
                                .class);
    }

    @Test
    void testSetMetricGroupPropagatesToPythonResource() {
        FlinkAgentsMetricGroup metricGroup = mock(FlinkAgentsMetricGroup.class);

        pythonChatModelSetup.setMetricGroup(metricGroup);

        verify(mockAdapter).setMetricGroup(mockChatModelSetup, metricGroup);
    }

    /**
     * The Python cache has already opened the setup. The Java proxy still needs to expand the
     * {@code skills_sources} marker for the local skill manager. The resolved names still have to
     * land on the wrapper, because the Java-side reader ({@code
     * ChatModelAction.injectBashToolArgs}) builds the bash tool's {@code allowed_script_dirs} from
     * {@code getSkills()} and a source-only declaration carries no explicit {@code skills}
     * argument.
     */
    @Test
    void openResolvesSkillsSourcesMarkerOntoTheWrapper() throws Exception {
        ResourceDescriptor descriptor =
                new ResourceDescriptor(
                        "flink_agentic_streams.integrations.chat_models.ollama.OllamaChatModelSetup",
                        Map.of(
                                "connection",
                                "test",
                                "skills_sources",
                                List.of(
                                        new SkillSourceSpec(
                                                "local", Map.of("path", "/data/skills")))));
        when(mockGetResource.resolveSkillNamesForSources(anyList()))
                .thenReturn(List.of("demo", "extra"));
        PythonChatModelSetup setup =
                new PythonChatModelSetup(
                        mockAdapter, mockChatModelSetup, descriptor, mockGetResource);

        setup.open();

        assertThat(setup.getSkills()).containsExactly("demo", "extra");
        verify(mockAdapter, never()).callMethod(eq(mockChatModelSetup), eq("open"), anyMap());
    }

    @Test
    void openKeepsExplicitSkillsFirstAndAppendsResolvedSources() throws Exception {
        ResourceDescriptor descriptor =
                new ResourceDescriptor(
                        "flink_agentic_streams.integrations.chat_models.ollama.OllamaChatModelSetup",
                        Map.of(
                                "connection",
                                "test",
                                "skills",
                                List.of("explicit"),
                                "skills_sources",
                                List.of(
                                        new SkillSourceSpec(
                                                "local", Map.of("path", "/data/skills")))));
        when(mockGetResource.resolveSkillNamesForSources(anyList()))
                .thenReturn(List.of("explicit", "demo"));
        PythonChatModelSetup setup =
                new PythonChatModelSetup(
                        mockAdapter, mockChatModelSetup, descriptor, mockGetResource);

        setup.open();

        assertThat(setup.getSkills()).containsExactly("explicit", "demo");
    }

    @Test
    void openLeavesSkillsNullWhenNoSourcesAreDeclared() throws Exception {
        pythonChatModelSetup.open();

        assertThat(pythonChatModelSetup.getSkills()).isNull();
        verify(mockAdapter, never()).callMethod(eq(mockChatModelSetup), eq("open"), anyMap());
    }
}
