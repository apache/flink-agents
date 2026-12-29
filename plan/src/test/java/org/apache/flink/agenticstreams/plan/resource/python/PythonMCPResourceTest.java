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
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.junit.jupiter.api.Test;
import pemja.core.object.PyObject;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PythonMCPResourceTest {

    @Test
    void releasesAllHandlesWhenToolMetadataLookupFails() throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject serverObject = mock(PyObject.class);
        PythonMCPServer server =
                new PythonMCPServer(
                        adapter,
                        serverObject,
                        mock(ResourceDescriptor.class),
                        mock(ResourceContext.class));
        PyObject first = mock(PyObject.class);
        PyObject second = mock(PyObject.class);
        PyObject third = mock(PyObject.class);
        when(adapter.getMcpResources("server", ResourceType.TOOL))
                .thenReturn(List.of(first, second, third));
        String metadata = "python_java_utils.get_java_tool_metadata_from_tool";
        when(adapter.invoke(metadata, first))
                .thenReturn(Map.of("name", "lookup", "description", "Lookup", "inputSchema", "{}"));
        RuntimeException failure = new IllegalStateException("metadata unavailable");
        when(adapter.invoke(metadata, second)).thenThrow(failure);

        assertThatThrownBy(() -> server.listTools("server")).isSameAs(failure);
        verify(first).close();
        verify(second).close();
        verify(third).close();
        verify(serverObject, never()).close();
        server.close();
    }

    @Test
    void closesDiscoveredResourcesOnce() throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject serverObject = mock(PyObject.class);
        PyObject toolObject = mock(PyObject.class);
        PyObject promptObject = mock(PyObject.class);
        PythonMCPServer server =
                new PythonMCPServer(
                        adapter,
                        serverObject,
                        mock(ResourceDescriptor.class),
                        mock(ResourceContext.class));

        when(adapter.getMcpResources("server", ResourceType.TOOL)).thenReturn(List.of(toolObject));
        when(adapter.invoke("python_java_utils.get_java_tool_metadata_from_tool", toolObject))
                .thenReturn(
                        Map.of(
                                "name", "tool",
                                "description", "description",
                                "inputSchema", "{}"));
        when(adapter.getMcpResources("server", ResourceType.PROMPT))
                .thenReturn(List.of(promptObject));

        PythonMCPTool tool = server.listTools("server").get(0);
        PythonMCPPrompt prompt = server.listPrompts("server").get(0);

        verify(toolObject, never()).close();
        verify(promptObject, never()).close();

        tool.close();
        prompt.close();
        server.close();
        tool.close();
        prompt.close();
        server.close();

        verify(adapter, never()).callMethod(toolObject, "close", Map.of());
        verify(adapter, never()).callMethod(promptObject, "close", Map.of());
        verify(adapter, never()).callMethod(serverObject, "close", Map.of());
        verify(toolObject).close();
        verify(promptObject).close();
        verify(serverObject).close();
    }

    @Test
    void discoveredPromptUsesTheSamePythonInstanceForNamingFormattingAndMetrics() throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject promptObject = mock(PyObject.class);
        FlinkAgentsMetricGroup metrics = mock(FlinkAgentsMetricGroup.class);
        when(promptObject.getAttr("name")).thenReturn("greeting");
        when(adapter.callMethod(promptObject, "format_string", Map.of("name", "Bob")))
                .thenReturn("Hello, Bob!");

        PythonMCPPrompt prompt = new PythonMCPPrompt(adapter, promptObject);
        prompt.setMetricGroup(metrics);

        assertThat(prompt.getName()).isEqualTo("greeting");
        assertThat(prompt.formatString(Map.of("name", "Bob"))).isEqualTo("Hello, Bob!");
        verify(adapter).setMetricGroup(promptObject, metrics);
        prompt.close();
    }

    @Test
    void releasesPromptBridgeValuesAfterConversion() throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject promptObject = mock(PyObject.class);
        PyObject messageObject = mock(PyObject.class);
        ChatMessage message = mock(ChatMessage.class);
        PythonMCPPrompt prompt = new PythonMCPPrompt(adapter, promptObject);

        when(adapter.invoke("python_java_utils.from_java_message_role", MessageRole.USER))
                .thenReturn("user");
        when(adapter.callMethod(eq(promptObject), eq("format_messages"), any(Map.class)))
                .thenReturn(List.of(messageObject));
        when(adapter.fromPythonChatMessage(messageObject)).thenReturn(message);

        assertThat(prompt.formatMessages(MessageRole.USER, Map.of())).containsExactly(message);

        verify(messageObject).close();

        prompt.close();
    }

    @Test
    void passesRoleTemplateVariableSeparatelyFromMessageRole() throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject promptObject = mock(PyObject.class);
        PythonMCPPrompt prompt = new PythonMCPPrompt(adapter, promptObject);

        when(adapter.invoke("python_java_utils.from_java_message_role", MessageRole.USER))
                .thenReturn("user");
        when(adapter.callMethod(eq(promptObject), eq("format_messages"), any(Map.class)))
                .thenReturn(List.of());

        prompt.formatMessages(MessageRole.USER, Map.of("role", "a pirate", "q", "hi"));

        verify(adapter)
                .callMethod(
                        promptObject,
                        "format_messages",
                        Map.of("role", "user", "variables", Map.of("role", "a pirate", "q", "hi")));

        prompt.close();
    }
}
