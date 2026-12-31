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
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import pemja.core.object.PyObject;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class PythonChatModelConnectionTest {
    @Mock private PythonResourceAdapter mockAdapter;

    @Mock private PyObject mockChatModel;

    @Mock private ResourceDescriptor mockDescriptor;

    @Mock private ResourceContext mockGetResource;

    private PythonChatModelConnection pythonChatModelConnection;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        pythonChatModelConnection =
                new PythonChatModelConnection(
                        mockAdapter, mockChatModel, mockDescriptor, mockGetResource);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            mocks.close();
        }
    }

    @Test
    void testProxyDoesNotReopenCachedConnection() throws Exception {
        pythonChatModelConnection.open();
        verify(mockAdapter, never()).callMethod(mockChatModel, "open", Map.of());
    }

    @Test
    void testConstructor() {
        assertThat(pythonChatModelConnection).isNotNull();
        assertThat(pythonChatModelConnection.getPythonResource()).isEqualTo(mockChatModel);
    }

    @Test
    void testGetPythonResourceWithNullChatModel() {
        PythonChatModelConnection connectionWithNullModel =
                new PythonChatModelConnection(mockAdapter, null, mockDescriptor, mockGetResource);

        Object result = connectionWithNullModel.getPythonResource();

        assertThat(result).isNull();
    }

    @Test
    void testChat() throws Exception {
        ChatMessage input = ChatMessage.user("flink");
        ChatResult output = mock(ChatResult.class);
        Tool tool = mock(Tool.class);
        when(tool.getMetadata()).thenReturn(new ToolMetadata("lookup", "Look up an item", "{}"));
        PyObject pythonInput = mock(PyObject.class);
        PyObject pythonOutput = mock(PyObject.class);
        Map<String, Object> params = Map.of("temperature", 0.7);

        when(mockAdapter.toPythonChatMessage(input)).thenReturn(pythonInput);
        Map<String, String> metadata =
                Map.of("name", "lookup", "description", "Look up an item", "inputSchema", "{}");
        when(mockAdapter.invoke(
                        "python_java_utils.chat_with_java_tools",
                        mockChatModel,
                        List.of(pythonInput),
                        List.of(metadata),
                        params))
                .thenReturn(pythonOutput);
        when(mockAdapter.fromPythonChatResult(pythonOutput)).thenReturn(output);

        assertThat(pythonChatModelConnection.chat(List.of(input), List.of(tool), params))
                .isSameAs(output);
        verify(pythonInput).close();
        verify(pythonOutput).close();
    }

    @Test
    void testInheritanceFromBaseChatModelConnection() {
        assertThat(pythonChatModelConnection).isInstanceOf(BaseChatModelConnection.class);
    }

    @Test
    void testImplementsPythonResourceWrapper() {
        assertThat(pythonChatModelConnection).isInstanceOf(PythonResourceWrapper.class);
    }

    @Test
    void testConstructorWithAllNullParameters() {
        PythonChatModelConnection connectionWithNulls =
                new PythonChatModelConnection(null, null, null, null);

        assertThat(connectionWithNulls).isNotNull();
        assertThat(connectionWithNulls.getPythonResource()).isNull();
    }
}
