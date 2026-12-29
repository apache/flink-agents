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

import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.junit.jupiter.api.Test;
import pemja.core.object.PyObject;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PythonMCPToolTest {

    private final PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
    private final PyObject pythonTool = mock(PyObject.class);

    private void stubMetadata() {
        when(adapter.invoke("python_java_utils.get_java_tool_metadata_from_tool", pythonTool))
                .thenReturn(
                        Map.of(
                                "name", "lookup",
                                "description", "Lookup a value.",
                                "inputSchema", "{\"type\":\"object\"}"));
    }

    @Test
    void bridgeExceptionHidesTheReasonFromTheModel() {
        stubMetadata();
        when(adapter.invoke("python_java_utils.invoke_python_tool_instance", pythonTool, Map.of()))
                .thenThrow(new IllegalStateException("interpreter closed"));

        ToolResponse response =
                new PythonMCPTool(adapter, pythonTool).call(new ToolParameters(Map.of()));

        assertThat(response.getBlocks())
                .containsExactly(new TextBlock("Error calling MCP tool 'lookup'."));
        assertThat(response.getError()).isEqualTo("interpreter closed");
    }

    @Test
    void preservesExplicitPythonMcpToolFailure() {
        stubMetadata();
        when(adapter.invoke(
                        "python_java_utils.invoke_python_tool_instance",
                        pythonTool,
                        Map.of("query", "flink")))
                .thenReturn(
                        Map.of(
                                "__flink_agents_tool_result__", "response",
                                "blocks",
                                        List.of(
                                                Map.of(
                                                        "type",
                                                        "text",
                                                        "text",
                                                        "retry with a narrower query")),
                                "error", "retry with a narrower query"));
        PythonMCPTool tool = new PythonMCPTool(adapter, pythonTool, "search-server");

        ToolResponse response = tool.call(new ToolParameters(Map.of("query", "flink")));

        assertThat(tool.getMcpServerName()).isEqualTo("search-server");
        assertThat(response.isError()).isTrue();
        assertThat(response.getError()).isEqualTo("retry with a narrower query");
        assertThat(response.getText()).isEqualTo("retry with a narrower query");
        verify(adapter)
                .invoke(
                        "python_java_utils.invoke_python_tool_instance",
                        pythonTool,
                        Map.of("query", "flink"));
    }
}
