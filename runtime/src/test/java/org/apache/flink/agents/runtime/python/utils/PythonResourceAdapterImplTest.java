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
package org.apache.flink.agents.runtime.python.utils;

import org.apache.flink.agents.api.hooks.ToolCallRequest;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.vectorstores.VectorStoreQueryResult;
import org.apache.flink.agents.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonResourceWrapper;
import org.apache.flink.agents.plan.resource.python.PythonTool;
import org.apache.flink.agents.plan.tools.AsyncTool;
import org.apache.flink.agents.plan.tools.HookedTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import pemja.core.PythonInterpreter;
import pemja.core.object.PyObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

public class PythonResourceAdapterImplTest {
    @Mock private PythonInterpreter mockInterpreter;

    @Mock private ResourceContext resourceContext;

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
                new PythonResourceAdapterImpl(resourceContext, interpreterManager, null);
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
    void testInitPythonResource() {
        String module = "test_module";
        String clazz = "TestClass";
        Map<String, Object> kwargs = new HashMap<>();
        kwargs.put("param1", "value1");
        kwargs.put("param2", 42);

        PyObject expectedResult = mock(PyObject.class);
        when(mockInterpreter.invoke(
                        PythonResourceAdapterImpl.CREATE_RESOURCE, module, clazz, kwargs))
                .thenReturn(expectedResult);

        PyObject result = pythonResourceAdapter.initPythonResource(module, clazz, kwargs);

        assertThat(result).isEqualTo(expectedResult);
        assertThat(kwargs).containsKey(PythonResourceAdapterImpl.RESOURCE_CONTEXT_KEY);
        verify(mockInterpreter)
                .invoke(PythonResourceAdapterImpl.CREATE_RESOURCE, module, clazz, kwargs);
    }

    @Test
    void testInitPythonResourcePropagatesAndClosesScopedResourceContext() throws Exception {
        PyObject rootPyContext = mock(PyObject.class);
        PyObject childPyContext = mock(PyObject.class);
        when(mockInterpreter.invoke(
                        PythonResourceAdapterImpl.GET_RESOURCE_CONTEXT, pythonResourceAdapter))
                .thenReturn(rootPyContext);
        pythonResourceAdapter.open();

        // Same or null context reuses the root Python resource context.
        Map<String, Object> rootKwargs = new HashMap<>();
        PyObject rootResource = mock(PyObject.class);
        when(mockInterpreter.invoke(
                        PythonResourceAdapterImpl.CREATE_RESOURCE,
                        "test_module",
                        "RootClass",
                        rootKwargs))
                .thenReturn(rootResource);
        assertThat(
                        pythonResourceAdapter.initPythonResource(
                                "test_module", "RootClass", rootKwargs, resourceContext))
                .isSameAs(rootResource);
        assertThat(rootKwargs.get(PythonResourceAdapterImpl.RESOURCE_CONTEXT_KEY))
                .isSameAs(rootPyContext);

        // Distinct child ResourceContext binds a cached scoped adapter using invokeOnOwner.
        ResourceContext childContext = mock(ResourceContext.class);
        ArgumentCaptor<Object> adapterCaptor = ArgumentCaptor.forClass(Object.class);
        when(mockInterpreter.invoke(
                        eq(PythonResourceAdapterImpl.GET_RESOURCE_CONTEXT),
                        adapterCaptor.capture()))
                .thenReturn(childPyContext);
        Map<String, Object> childKwargs1 = new HashMap<>();
        PyObject childResource1 = mock(PyObject.class);
        when(mockInterpreter.invoke(
                        PythonResourceAdapterImpl.CREATE_RESOURCE,
                        "test_module",
                        "ChildClass1",
                        childKwargs1))
                .thenReturn(childResource1);

        assertThat(
                        pythonResourceAdapter.initPythonResource(
                                "test_module", "ChildClass1", childKwargs1, childContext))
                .isSameAs(childResource1);
        assertThat(childKwargs1.get(PythonResourceAdapterImpl.RESOURCE_CONTEXT_KEY))
                .isSameAs(childPyContext);

        // Scoped Python context resolves resources against childContext, not root resourceContext.
        Resource childConn = mock(Resource.class);
        when(childContext.getResource("scoped_conn", ResourceType.MEDIA_MODEL_CONNECTION))
                .thenReturn(childConn);
        when(mockInterpreter.invoke(
                        eq(PythonResourceAdapterImpl.FROM_JAVA_RESOURCE),
                        eq("media_model_connection"),
                        any(Map.class)))
                .thenReturn("py-scoped-conn");
        PythonResourceAdapterImpl scopedAdapter =
                (PythonResourceAdapterImpl) adapterCaptor.getValue();
        assertThat(scopedAdapter.getResource("scoped_conn", "media_model_connection"))
                .isEqualTo("py-scoped-conn");
        verify(childContext).getResource("scoped_conn", ResourceType.MEDIA_MODEL_CONNECTION);
        verify(resourceContext, never())
                .getResource("scoped_conn", ResourceType.MEDIA_MODEL_CONNECTION);

        // Second lookup for the same childContext reuses the cached scoped adapter.
        Map<String, Object> childKwargs2 = new HashMap<>();
        PyObject childResource2 = mock(PyObject.class);
        when(mockInterpreter.invoke(
                        PythonResourceAdapterImpl.CREATE_RESOURCE,
                        "test_module",
                        "ChildClass2",
                        childKwargs2))
                .thenReturn(childResource2);
        assertThat(
                        pythonResourceAdapter.initPythonResource(
                                "test_module", "ChildClass2", childKwargs2, childContext))
                .isSameAs(childResource2);
        assertThat(childKwargs2.get(PythonResourceAdapterImpl.RESOURCE_CONTEXT_KEY))
                .isSameAs(childPyContext);
        verify(mockInterpreter, times(2))
                .invoke(
                        eq(PythonResourceAdapterImpl.GET_RESOURCE_CONTEXT),
                        any(PythonResourceAdapterImpl.class));

        pythonResourceAdapter.close();
        verify(childPyContext).close();
        verify(rootPyContext).close();
    }

    @Test
    void testOpen() {

        pythonResourceAdapter.open();

        verify(mockInterpreter)
                .invoke(PythonResourceAdapterImpl.GET_RESOURCE_CONTEXT, pythonResourceAdapter);
    }

    @Test
    void testCloseReleasesPythonResourceContextOnce() throws Exception {
        PyObject pythonResourceContext = mock(PyObject.class);
        when(mockInterpreter.invoke(
                        PythonResourceAdapterImpl.GET_RESOURCE_CONTEXT, pythonResourceAdapter))
                .thenReturn(pythonResourceContext);
        pythonResourceAdapter.open();

        pythonResourceAdapter.close();
        pythonResourceAdapter.close();

        verify(pythonResourceContext).close();
    }

    @Test
    void testGetResourceWithPythonResourceWrapper() throws Exception {
        String resourceName = "test_resource";
        String resourceType = "chat_model";
        PythonResourceWrapper mockPythonChatModelSetup = mock(PythonChatModelSetup.class);
        Object expectedPythonResource = new Object();

        when(resourceContext.getResource(resourceName, ResourceType.CHAT_MODEL))
                .thenReturn((Resource) mockPythonChatModelSetup);
        when(mockPythonChatModelSetup.getPythonResource()).thenReturn(expectedPythonResource);

        Object result = pythonResourceAdapter.getResource(resourceName, resourceType);

        assertThat(result).isEqualTo(expectedPythonResource);
        verify(resourceContext).getResource(resourceName, ResourceType.CHAT_MODEL);
        verify(mockPythonChatModelSetup).getPythonResource();
    }

    @Test
    void getResourcePassesTheOriginalToolAndAdapterToPython() throws Exception {
        String resourceName = "test_tool";
        String resourceType = "tool";
        Tool mockTool = mock(Tool.class);
        Object expectedPythonTool = new Object();
        JavaResourceAdapter javaAdapter = new JavaResourceAdapter(resourceContext, null);
        PythonResourceAdapterImpl adapter =
                new PythonResourceAdapterImpl(resourceContext, interpreterManager, javaAdapter);

        when(resourceContext.getResource(resourceName, ResourceType.TOOL)).thenReturn(mockTool);
        when(mockInterpreter.invoke(
                        PythonResourceAdapterImpl.FROM_JAVA_TOOL, mockTool, javaAdapter))
                .thenReturn(expectedPythonTool);

        Object result = adapter.getResource(resourceName, resourceType);

        assertThat(result).isEqualTo(expectedPythonTool);
        verify(resourceContext).getResource(resourceName, ResourceType.TOOL);
        verify(mockInterpreter)
                .invoke(PythonResourceAdapterImpl.FROM_JAVA_TOOL, mockTool, javaAdapter);
    }

    @Test
    void toolsWithoutSynchronousJavaExecutionExposeOnlyMetadata() {
        Tool asyncTool = mock(Tool.class, withSettings().extraInterfaces(AsyncTool.class));
        PythonResourceAdapterImpl adapter = adapterWithJavaResourceAdapter();
        for (Tool tool : List.of(asyncTool, mock(PythonTool.class))) {
            adapter.convertToPythonTool(tool);
            verify(mockInterpreter).invoke(PythonResourceAdapterImpl.FROM_JAVA_TOOL, tool, null);
        }
    }

    @Test
    void testGetResourceWithPrompt() throws Exception {
        String resourceName = "test_prompt";
        String resourceType = "prompt";
        Prompt mockPrompt = mock(Prompt.class);
        Object expectedPythonPrompt = new Object();
        JavaResourceAdapter javaResourceAdapter =
                new JavaResourceAdapter(resourceContext, getClass().getClassLoader());
        PythonResourceAdapterImpl promptAdapter =
                new PythonResourceAdapterImpl(
                        resourceContext, interpreterManager, javaResourceAdapter);

        when(resourceContext.getResource(resourceName, ResourceType.PROMPT)).thenReturn(mockPrompt);
        when(mockInterpreter.invoke(
                        PythonResourceAdapterImpl.FROM_JAVA_PROMPT,
                        mockPrompt,
                        javaResourceAdapter))
                .thenReturn(expectedPythonPrompt);

        Object result = promptAdapter.getResource(resourceName, resourceType);

        assertThat(result).isEqualTo(expectedPythonPrompt);
        verify(resourceContext).getResource(resourceName, ResourceType.PROMPT);
        // The prompt instance and the bridge cross together: the wrapper formats
        // messages by handing that instance back to the bridge, so formatting never
        // resolves the prompt by name.
        verify(mockInterpreter)
                .invoke(
                        PythonResourceAdapterImpl.FROM_JAVA_PROMPT,
                        mockPrompt,
                        javaResourceAdapter);
    }

    @Test
    void testGetResourceWithRegularResource() throws Exception {
        String resourceName = "test_resource";
        String resourceType = "chat_model";
        Resource mockResource = mock(Resource.class);

        when(resourceContext.getResource(resourceName, ResourceType.CHAT_MODEL))
                .thenReturn(mockResource);

        pythonResourceAdapter.getResource(resourceName, resourceType);

        verify(mockInterpreter)
                .invoke(
                        eq(PythonResourceAdapterImpl.FROM_JAVA_RESOURCE),
                        eq(resourceType),
                        any(Map.class));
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

    /**
     * A Python chat model running inside a Java agent reaches the agent's skill manager through
     * this adapter — it is the object handed to {@code python_java_utils.get_resource_context}. The
     * bridge therefore has to expose the skill methods the Python wrapper forwards to, and the
     * specs have to reach the Java context retyped rather than as raw wire maps.
     */
    @Test
    @SuppressWarnings("unchecked")
    void resolveSkillNamesForSourcesDelegatesThroughRealJavaResourceAdapter() throws Exception {
        when(resourceContext.resolveSkillNamesForSources(anyList())).thenReturn(List.of("demo"));

        List<String> resolved =
                adapterWithJavaResourceAdapter()
                        .resolveSkillNamesForSources(
                                List.of(
                                        Map.<String, Object>of(
                                                "scheme",
                                                "Local",
                                                "params",
                                                Map.of("path", "/data"))));

        assertThat(resolved).containsExactly("demo");
        ArgumentCaptor<List<SkillSourceSpec>> captor = ArgumentCaptor.forClass(List.class);
        verify(resourceContext).resolveSkillNamesForSources(captor.capture());
        assertThat(captor.getValue())
                .containsExactly(new SkillSourceSpec("local", Map.of("path", "/data")));
    }

    @Test
    void generateAvailableSkillsPromptAndGetSkillDirsDelegateThroughBridge() throws Exception {
        when(resourceContext.generateAvailableSkillsPrompt(List.of("demo")))
                .thenReturn("<available_skills>demo</available_skills>");
        when(resourceContext.getSkillDirs(List.of("demo"))).thenReturn(List.of("/tmp/demo"));

        PythonResourceAdapterImpl adapter = adapterWithJavaResourceAdapter();

        assertThat(adapter.generateAvailableSkillsPrompt(List.of("demo")))
                .isEqualTo("<available_skills>demo</available_skills>");
        assertThat(adapter.getSkillDirs(List.of("demo"))).containsExactly("/tmp/demo");
    }

    private PythonResourceAdapterImpl adapterWithJavaResourceAdapter() {
        return new PythonResourceAdapterImpl(
                resourceContext,
                interpreterManager,
                new JavaResourceAdapter(resourceContext, null));
    }
}
