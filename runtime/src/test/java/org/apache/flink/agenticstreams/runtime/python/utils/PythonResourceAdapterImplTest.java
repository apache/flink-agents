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
package org.apache.flink.agenticstreams.runtime.python.utils;

import org.apache.flink.agenticstreams.api.hooks.ToolCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQueryResult;
import org.apache.flink.agenticstreams.plan.resource.python.PythonTool;
import org.apache.flink.agenticstreams.plan.tools.AsyncTool;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import pemja.core.PythonInterpreter;
import pemja.core.object.PyObject;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

public class PythonResourceAdapterImplTest {
    @Mock private PythonInterpreter mockInterpreter;

    @Mock private PyObject pythonCache;

    private PythonResourceAdapterImpl pythonResourceAdapter;
    private PythonInterpreterManager interpreterManager;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        PythonInterpreterTestUtils.enableFaultEnvelope(mockInterpreter);
        interpreterManager =
                new PythonInterpreterManager(
                        mockInterpreter,
                        () -> {
                            throw new AssertionError("unexpected worker interpreter");
                        },
                        ignored -> {});
        pythonResourceAdapter =
                new PythonResourceAdapterImpl(pythonCache, interpreterManager, null);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            interpreterManager.close();
            mocks.close();
        }
    }

    @Test
    void pythonPostHookRequiresAResponse() {
        ToolResponse original = ToolResponse.text("original");
        ToolHookContext ctx =
                new HookedTool.Context(
                        ToolCallRequest.of("search", new ToolParameters()), original);
        for (Map<String, Object> response :
                List.<Map<String, Object>>of(
                        Map.of(),
                        Collections.singletonMap("result", null),
                        Map.of("result", "raw"),
                        Map.of("result", Map.of("value", "raw")))) {
            when(mockInterpreter.invoke(
                            eq(
                                    PythonResourceAdapterImpl.PYTHON_MODULE_PREFIX
                                            + "invoke_python_tool_hook"),
                            eq("module"),
                            eq("audit"),
                            anyMap()))
                    .thenReturn(response);
            assertThatThrownBy(
                            () ->
                                    pythonResourceAdapter.invokePythonToolHook(
                                            "module", "audit", ctx))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ToolResponse");
            assertThat(ctx.getResult()).isSameAs(original);
        }
    }

    @Test
    void toolsWithoutSynchronousJavaExecutionExposeOnlyMetadata() {
        Tool asyncTool = mock(Tool.class, withSettings().extraInterfaces(AsyncTool.class));
        PythonResourceAdapterImpl adapter =
                new PythonResourceAdapterImpl(
                        pythonCache, interpreterManager, new JavaResourceAdapter(null, null));
        for (Tool tool : List.of(asyncTool, mock(PythonTool.class))) {
            adapter.convertToPythonTool(tool);
            verify(mockInterpreter).invoke(PythonResourceAdapterImpl.FROM_JAVA_TOOL, tool, null);
        }
    }

    @Test
    void testCallMethod() {
        // Arrange
        Object obj = new Object();
        String methodName = "test_method";
        Map<String, Object> kwargs = Map.of("param", "value");
        Object expectedResult = "method_result";

        when(mockInterpreter.invoke(PythonResourceAdapterImpl.CALL_METHOD, obj, methodName, kwargs))
                .thenReturn(expectedResult);

        Object result = pythonResourceAdapter.callMethod(obj, methodName, kwargs);

        assertThat(result).isEqualTo(expectedResult);
        verify(mockInterpreter)
                .invoke(PythonResourceAdapterImpl.CALL_METHOD, obj, methodName, kwargs);
    }

    @Test
    void closesRetrievedDocumentsAfterQueryResultConversion() throws Exception {
        PyObject pythonResult = mock(PyObject.class);
        PyObject pythonDocument = mock(PyObject.class);
        when(pythonResult.getAttr("documents", List.class)).thenReturn(List.of(pythonDocument));
        when(pythonDocument.getAttr("content", String.class)).thenReturn("content");
        when(pythonDocument.getAttr("metadata", Map.class)).thenReturn(Map.of("source", "test"));
        when(pythonDocument.getAttr("id", String.class)).thenReturn("doc-1");

        VectorStoreQueryResult result =
                pythonResourceAdapter.fromPythonVectorStoreQueryResult(pythonResult);

        assertThat(result.getDocuments().get(0).getContent()).isEqualTo("content");
        verify(pythonDocument).close();
    }

    @Test
    void testSetMetricGroup() {
        Object pythonResource = new Object();
        FlinkAgentsMetricGroup metricGroup = mock(FlinkAgentsMetricGroup.class);

        pythonResourceAdapter.setMetricGroup(pythonResource, metricGroup);

        verify(mockInterpreter)
                .invoke(PythonResourceAdapterImpl.SET_METRIC_GROUP, pythonResource, metricGroup);
    }

    @Test
    void testInvoke() {
        String name = "test_function";
        Object[] args = {"arg1", 42, true};
        Object expectedResult = "invoke_result";

        when(mockInterpreter.invoke(name, args)).thenReturn(expectedResult);

        Object result = pythonResourceAdapter.invoke(name, args);

        assertThat(result).isEqualTo(expectedResult);
        verify(mockInterpreter).invoke(name, args);
    }
}
