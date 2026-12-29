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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.runtime.python.context.PythonRunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.utils.RuntimeIdentity;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import pemja.core.PythonInterpreter;
import pemja.core.object.PyObject;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterTestUtils.mockInterpreter;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Tests for {@link PythonActionExecutor}. */
class PythonActionExecutorTest {

    private static final String CREATE_ASYNC_THREAD_POOL =
            "flink_runner_context.create_async_thread_pool";
    private static final String CLOSE_ASYNC_THREAD_POOL =
            "flink_runner_context.close_async_thread_pool";
    private static final String CREATE_FLINK_RUNNER_CONTEXT =
            "flink_runner_context.create_flink_runner_context";
    private static final String CLOSE_FLINK_RUNNER_CONTEXT =
            "flink_runner_context.close_flink_runner_context";
    private static final String INITIALIZE_RESOURCE_SCOPE =
            "flink_runner_context.initialize_resource_scope";
    private static final String EAGER_MATERIALIZE = "flink_runner_context.eager_materialize";
    private static final String CONVERT_JSON_TO_PYTHON_EVENT =
            "python_java_utils.convert_json_to_python_event";
    private static final String CALL_PYTHON_AWAITABLE = "function.call_python_awaitable";
    private static final String CALL_PYTHON_FUNCTION = "function.call_python_function";

    @Test
    void keepsActionConversionInvocationAndAwaitableOnCallingThreadsInterpreter() throws Exception {
        PythonInterpreter owner = mockInterpreter();
        PythonInterpreter worker = mockInterpreter();
        PythonInterpreterManager manager =
                new PythonInterpreterManager(owner, () -> worker, ignored -> {});
        PythonRunnerContextImpl runnerContext = mock(PythonRunnerContextImpl.class);
        PyObject pythonRunnerContext = mock(PyObject.class);
        PyObject pythonEvent = mock(PyObject.class);
        PyObject createdAwaitable = mock(PyObject.class);
        PyObject retrievedAwaitable = mock(PyObject.class);
        PythonFunction function = new PythonFunction("test_module", "test_action");
        Event event = new Event("test_event");
        String eventJson = new ObjectMapper().writeValueAsString(event);
        ExecutorService executorService = Executors.newSingleThreadExecutor();
        AtomicReference<String> awaitableRef = new AtomicReference<>();

        when(worker.invoke("python_java_utils.convert_json_to_python_event", eventJson))
                .thenReturn(pythonEvent);
        when(worker.invoke(
                        "function.call_python_function",
                        "test_module",
                        "test_action",
                        new Object[] {pythonEvent, pythonRunnerContext}))
                .thenReturn(createdAwaitable);
        when(worker.get(org.mockito.ArgumentMatchers.anyString())).thenReturn(retrievedAwaitable);
        when(worker.invoke("function.call_python_awaitable", retrievedAwaitable))
                .thenReturn(new Object[] {false, null});

        PythonActionExecutor actionExecutor =
                new PythonActionExecutor(manager, null, null, runnerContext, "test-job");
        setField(actionExecutor, "pythonRunnerContext", pythonRunnerContext);
        try {
            boolean finished =
                    executorService
                            .submit(
                                    () -> {
                                        String ref =
                                                actionExecutor.executePythonFunction(
                                                        function, event);
                                        awaitableRef.set(ref);
                                        return actionExecutor.callPythonAwaitable(ref);
                                    })
                            .get(5, TimeUnit.SECONDS);

            assertThat(finished).isFalse();
            assertThat(awaitableRef.get()).startsWith("python_awaitable_");
            verify(worker).set(awaitableRef.get(), createdAwaitable);
            verify(pythonEvent).close();
            verify(createdAwaitable).close();
            verify(retrievedAwaitable).close();
            verifyNoInteractions(owner);
        } finally {
            executorService.shutdownNow();
            manager.close();
        }
    }

    @Test
    void loadsEventAttachmentsBeforeCallingPythonFunction() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor =
                newExecutor(interpreter, mock(PythonRunnerContextImpl.class));
        PythonFunction function = new PythonFunction("test_module", "test_action");
        PyObject runnerContext = mock(PyObject.class);
        PyObject pythonEvent = mock(PyObject.class);
        setField(executor, "pythonRunnerContext", runnerContext);
        when(interpreter.invoke(same(CONVERT_JSON_TO_PYTHON_EVENT), anyString()))
                .thenReturn(pythonEvent);
        when(interpreter.invoke(
                        CALL_PYTHON_FUNCTION,
                        "test_module",
                        "test_action",
                        new Object[] {pythonEvent, runnerContext}))
                .thenReturn(null);

        executor.executePythonFunction(function, new Event("test-event"));

        InOrder invocationOrder = inOrder(interpreter);
        invocationOrder
                .verify(interpreter)
                .invoke(
                        "python_java_utils.load_event_attachments_for_action",
                        pythonEvent,
                        runnerContext);
        invocationOrder
                .verify(interpreter)
                .invoke(
                        CALL_PYTHON_FUNCTION,
                        "test_module",
                        "test_action",
                        new Object[] {pythonEvent, runnerContext});
    }

    @Test
    void resolvesPickledPythonKeyTextFromPyFlinkKeyRow() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);
        byte[] pickledKey = new byte[] {1, 2, 3};
        when(interpreter.invoke(
                        "python_java_utils.convert_to_python_key_text", pickledKey, "pickled"))
                .thenReturn("7");

        assertThat(executor.resolveKeyText(Row.of(pickledKey), true)).isEqualTo("7");
        verify(interpreter)
                .invoke("python_java_utils.convert_to_python_key_text", pickledKey, "pickled");
    }

    @Test
    void resolvesExplicitPyFlinkKeyTypesWithStringValueOf() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);

        assertThat(executor.resolveKeyText(Row.of(7L), false)).isEqualTo("7");
        assertThat(executor.resolveKeyText(Row.of(42), false)).isEqualTo("42");
    }

    @Test
    void resolvesExplicitByteArrayWithoutUnpickling() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);
        byte[] firstKey = new byte[] {'N', '.'};
        byte[] secondKey = new byte[] {(byte) 0x80, 0x04, 'N', '.'};
        when(interpreter.invoke(
                        "python_java_utils.convert_to_python_key_text", firstKey, "explicit"))
                .thenReturn("b'N.'");
        when(interpreter.invoke(
                        "python_java_utils.convert_to_python_key_text", secondKey, "explicit"))
                .thenReturn("b'\\x80\\x04N.'");

        assertThat(executor.resolveKeyText(Row.of(firstKey), false)).isEqualTo("b'N.'");
        assertThat(executor.resolveKeyText(Row.of(secondKey), false)).isEqualTo("b'\\x80\\x04N.'");
        verify(interpreter)
                .invoke("python_java_utils.convert_to_python_key_text", firstKey, "explicit");
        verify(interpreter)
                .invoke("python_java_utils.convert_to_python_key_text", secondKey, "explicit");
    }

    @Test
    void propagatesDecodeFailure() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);
        byte[] malformedKey = new byte[] {2};
        when(interpreter.invoke(
                        "python_java_utils.convert_to_python_key_text", malformedKey, "pickled"))
                .thenThrow(new RuntimeException("bad pickle"));

        assertThatThrownBy(() -> executor.resolveKeyText(Row.of(malformedKey), true))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("bad pickle");
    }

    /**
     * A failing thread-pool shutdown must not skip the runner-context cleanup. That cleanup
     * releases the Python context's long-term memory and resource cache, and {@code
     * PythonBridgeManager} closes the interpreter immediately behind this call, so a skipped
     * cleanup never runs at all.
     */
    @Test
    void closeCleansRunnerContextWhenThreadPoolShutdownFails() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);
        PyObject threadPool = mock(PyObject.class);
        PyObject runnerContext = mock(PyObject.class);
        setField(executor, "pythonAsyncThreadPool", threadPool);
        setField(executor, "pythonRunnerContext", runnerContext);
        when(interpreter.invoke("flink_runner_context.close_async_thread_pool", threadPool))
                .thenThrow(new RuntimeException("thread pool shutdown failed"));

        assertThatThrownBy(executor::close)
                .isInstanceOf(RuntimeException.class)
                .hasMessage("thread pool shutdown failed")
                // A lone failure arrives with nothing attached to it.
                .satisfies(thrown -> assertThat(thrown.getSuppressed()).isEmpty());

        verify(interpreter)
                .invoke("flink_runner_context.close_flink_runner_context", runnerContext);
        // The handle is released even on the failing path, so a repeated close cannot double-free.
        assertThat(executor.getPythonRunnerContext()).isNull();
    }

    /** The first failure is rethrown and the later one is attached as suppressed, never dropped. */
    @Test
    void closeReportsFirstFailureWithLaterOneSuppressed() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);
        PyObject threadPool = mock(PyObject.class);
        PyObject runnerContext = mock(PyObject.class);
        setField(executor, "pythonAsyncThreadPool", threadPool);
        setField(executor, "pythonRunnerContext", runnerContext);
        when(interpreter.invoke("flink_runner_context.close_async_thread_pool", threadPool))
                .thenThrow(new RuntimeException("thread pool shutdown failed"));
        when(interpreter.invoke("flink_runner_context.close_flink_runner_context", runnerContext))
                .thenThrow(new RuntimeException("runner context cleanup failed"));

        assertThatThrownBy(executor::close)
                .isInstanceOf(RuntimeException.class)
                .hasMessage("thread pool shutdown failed")
                .satisfies(
                        thrown ->
                                assertThat(thrown.getSuppressed())
                                        .extracting(Throwable::getMessage)
                                        .containsExactly("runner context cleanup failed"));
    }

    /**
     * Pins the handler to {@code Throwable}: a non-{@code Exception} failure from the thread-pool
     * shutdown must still release the runner context, and must reach the caller unwrapped.
     */
    @Test
    void closeCleansRunnerContextWhenThreadPoolShutdownThrowsError() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);
        PyObject threadPool = mock(PyObject.class);
        PyObject runnerContext = mock(PyObject.class);
        setField(executor, "pythonAsyncThreadPool", threadPool);
        setField(executor, "pythonRunnerContext", runnerContext);
        OutOfMemoryError failure = new OutOfMemoryError("thread pool shutdown failed");
        when(interpreter.invoke("flink_runner_context.close_async_thread_pool", threadPool))
                .thenThrow(failure);

        assertThatThrownBy(executor::close).isSameAs(failure);

        verify(interpreter)
                .invoke("flink_runner_context.close_flink_runner_context", runnerContext);
    }

    private static void setField(PythonActionExecutor executor, String name, Object value)
            throws Exception {
        Field field = PythonActionExecutor.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(executor, value);
    }

    @Test
    void releasesPythonObjectsAfterLogicalCleanup() throws Exception {
        TestFixture fixture = createOpenedExecutor();
        clearInvocations(fixture.interpreter, fixture.asyncThreadPool, fixture.runnerContextObject);

        fixture.executor.close();

        InOrder closeOrder =
                inOrder(fixture.interpreter, fixture.asyncThreadPool, fixture.runnerContextObject);
        closeOrder
                .verify(fixture.interpreter)
                .invoke(CLOSE_ASYNC_THREAD_POOL, fixture.asyncThreadPool);
        closeOrder.verify(fixture.asyncThreadPool).close();
        closeOrder
                .verify(fixture.interpreter)
                .invoke(CLOSE_FLINK_RUNNER_CONTEXT, fixture.runnerContextObject);
        closeOrder.verify(fixture.runnerContextObject).close();
    }

    @Test
    void releasesBothPythonObjectsWhenLogicalCleanupFails() throws Exception {
        TestFixture fixture = createOpenedExecutor();
        RuntimeException asyncFailure = new RuntimeException("async cleanup failed");
        RuntimeException contextFailure = new RuntimeException("context cleanup failed");
        doThrow(asyncFailure)
                .when(fixture.interpreter)
                .invoke(CLOSE_ASYNC_THREAD_POOL, fixture.asyncThreadPool);
        doThrow(contextFailure)
                .when(fixture.interpreter)
                .invoke(CLOSE_FLINK_RUNNER_CONTEXT, fixture.runnerContextObject);

        assertThatThrownBy(fixture.executor::close)
                .isSameAs(asyncFailure)
                .hasSuppressedException(contextFailure);
        InOrder closeOrder =
                inOrder(fixture.interpreter, fixture.asyncThreadPool, fixture.runnerContextObject);
        closeOrder
                .verify(fixture.interpreter)
                .invoke(CLOSE_ASYNC_THREAD_POOL, fixture.asyncThreadPool);
        closeOrder.verify(fixture.asyncThreadPool).close();
        closeOrder
                .verify(fixture.interpreter)
                .invoke(CLOSE_FLINK_RUNNER_CONTEXT, fixture.runnerContextObject);
        closeOrder.verify(fixture.runnerContextObject).close();

        clearInvocations(fixture.interpreter, fixture.asyncThreadPool, fixture.runnerContextObject);
        fixture.executor.close();
        verifyNoInteractions(
                fixture.interpreter, fixture.asyncThreadPool, fixture.runnerContextObject);
    }

    @Test
    void closesPythonEventAfterSynchronousAction() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonRunnerContextImpl runnerContext = mock(PythonRunnerContextImpl.class);
        PythonActionExecutor executor = newExecutor(interpreter, runnerContext);
        PythonFunction function = new PythonFunction("test_module", "test_action");
        PyObject pythonEvent = mock(PyObject.class);
        when(interpreter.invoke(same(CONVERT_JSON_TO_PYTHON_EVENT), anyString()))
                .thenReturn(pythonEvent);
        when(interpreter.invoke(
                        CALL_PYTHON_FUNCTION,
                        "test_module",
                        "test_action",
                        new Object[] {pythonEvent, null}))
                .thenReturn(null);

        assertThat(executor.executePythonFunction(function, new InputEvent(1L))).isNull();

        verify(pythonEvent).close();
    }

    @Test
    void discardsPendingEventsWhenInitialPythonFunctionFails() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonRunnerContextImpl runnerContext =
                new PythonRunnerContextImpl(
                        null,
                        () -> {},
                        new AgentPlan(Map.of()),
                        null,
                        "test-job",
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        runnerContext.setOutputIdentities(
                new RuntimeIdentity.OutputIdentityAllocator("test-execution"));
        PythonActionExecutor executor = newExecutor(interpreter, runnerContext);
        PythonFunction function = new PythonFunction("test_module", "test_action");
        PyObject pythonEvent = mock(PyObject.class);
        Event ordinaryEvent = new Event("ordinary-event");
        RuntimeException failure = new RuntimeException("initial function failed");
        when(interpreter.invoke(same(CONVERT_JSON_TO_PYTHON_EVENT), anyString()))
                .thenReturn(pythonEvent);
        when(interpreter.invoke(
                        CALL_PYTHON_FUNCTION,
                        "test_module",
                        "test_action",
                        new Object[] {pythonEvent, null}))
                .thenAnswer(
                        invocation -> {
                            runnerContext.sendEvent(ordinaryEvent);
                            throw failure;
                        });

        assertThatThrownBy(() -> executor.executePythonFunction(function, new InputEvent(1L)))
                .isInstanceOf(PythonActionExecutor.PythonActionExecutionException.class)
                .hasMessage("Failed to execute Python action")
                .hasCause(failure);

        assertThat(runnerContext.getPendingEvents()).isEmpty();
        assertThat(runnerContext.drainEventsAtActionFinish(null)).isEmpty();
        verify(pythonEvent).close();
    }

    @Test
    void closesTemporaryWrappersAfterStoringAwaitable() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonRunnerContextImpl runnerContext = mock(PythonRunnerContextImpl.class);
        PythonActionExecutor executor = newExecutor(interpreter, runnerContext);
        PythonFunction function = new PythonFunction("test_module", "test_action");
        PyObject pythonEvent = mock(PyObject.class);
        PyObject pythonAwaitable = mock(PyObject.class);
        when(interpreter.invoke(same(CONVERT_JSON_TO_PYTHON_EVENT), anyString()))
                .thenReturn(pythonEvent);
        when(interpreter.invoke(
                        CALL_PYTHON_FUNCTION,
                        "test_module",
                        "test_action",
                        new Object[] {pythonEvent, null}))
                .thenReturn(pythonAwaitable);

        String pythonAwaitableRef = executor.executePythonFunction(function, new InputEvent(1L));

        ArgumentCaptor<String> refCaptor = ArgumentCaptor.forClass(String.class);
        verify(interpreter).set(refCaptor.capture(), same(pythonAwaitable));
        assertThat(pythonAwaitableRef)
                .isEqualTo(refCaptor.getValue())
                .startsWith("python_awaitable_");
        InOrder awaitableCloseOrder = inOrder(interpreter, pythonAwaitable);
        awaitableCloseOrder.verify(interpreter).set(pythonAwaitableRef, pythonAwaitable);
        awaitableCloseOrder.verify(pythonAwaitable).close();
        InOrder eventCloseOrder = inOrder(interpreter, pythonEvent);
        eventCloseOrder.verify(interpreter).set(pythonAwaitableRef, pythonAwaitable);
        eventCloseOrder.verify(pythonEvent).close();
    }

    @Test
    void closesRetrievedAwaitableWhileItIsPending() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);
        PyObject pythonAwaitable = mock(PyObject.class);
        PyObject yieldedValue = mock(PyObject.class);
        String pythonAwaitableRef = "python_awaitable_1";
        when(interpreter.get(pythonAwaitableRef)).thenReturn(pythonAwaitable);
        when(interpreter.invoke(CALL_PYTHON_AWAITABLE, pythonAwaitable))
                .thenReturn(
                        new Object[] {false, Map.of("items", List.of(yieldedValue, yieldedValue))});

        assertThat(executor.callPythonAwaitable(pythonAwaitableRef)).isFalse();

        verify(pythonAwaitable).close();
        verify(yieldedValue).close();
        verify(interpreter, never()).exec(anyString());
    }

    @Test
    void deletesCompletedAwaitableAndClosesRetrievedWrapper() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonActionExecutor executor = newExecutor(interpreter);
        PyObject pythonAwaitable = mock(PyObject.class);
        PyObject returnedValue = mock(PyObject.class);
        String pythonAwaitableRef = "python_awaitable_1";
        when(interpreter.get(pythonAwaitableRef)).thenReturn(pythonAwaitable);
        when(interpreter.invoke(CALL_PYTHON_AWAITABLE, pythonAwaitable))
                .thenReturn(new Object[] {true, new Object[] {returnedValue}});

        assertThat(executor.callPythonAwaitable(pythonAwaitableRef)).isTrue();

        InOrder interpreterOrder = inOrder(interpreter);
        interpreterOrder.verify(interpreter).invoke(CALL_PYTHON_AWAITABLE, pythonAwaitable);
        interpreterOrder.verify(interpreter).exec("del " + pythonAwaitableRef);
        verify(returnedValue).close();
        verify(pythonAwaitable).close();
    }

    @Test
    void rootAdapterUsesTheRunnerCacheAndReleasesItsHandle() throws Exception {
        TestFixture fixture = createOpenedExecutor();
        PyObject cache = mock(PyObject.class);
        PyObject model = mock(PyObject.class);
        when(fixture.interpreter.invoke(
                        "flink_runner_context.get_resource_cache", fixture.runnerContextObject))
                .thenReturn(cache);
        when(fixture.interpreter.invoke(
                        "python_java_utils.get_resource", cache, "model", "chat_model"))
                .thenReturn(model);
        try (PythonActionExecutor executor = fixture.executor;
                PythonResourceAdapterImpl adapter = executor.rootResourceAdapter()) {
            assertThat(adapter.getResource("model", "chat_model")).isSameAs(model);
            adapter.close();
        }
        verify(cache).close();
        verify(model, never()).close();
    }

    @Test
    void initializeResourceScopeBindsChildContextAndEagerMaterializePassesScopeName()
            throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonRunnerContextImpl runnerContext = mock(PythonRunnerContextImpl.class);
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
        PyObject pythonRunnerContext = mock(PyObject.class);
        PythonActionExecutor executor =
                new PythonActionExecutor(
                        newInterpreterManager(interpreter),
                        new AgentPlan(new HashMap<>(), new HashMap<>()),
                        rootAdapter,
                        runnerContext,
                        "job-1");
        setField(executor, "pythonRunnerContext", pythonRunnerContext);

        ArgumentCaptor<JavaResourceAdapter> scopeAdapterCaptor =
                ArgumentCaptor.forClass(JavaResourceAdapter.class);
        executor.initializeResourceScope("child#1", "child-plan-json", childContext);
        verify(interpreter)
                .invoke(
                        eq(INITIALIZE_RESOURCE_SCOPE),
                        same(pythonRunnerContext),
                        eq("child#1"),
                        eq("child-plan-json"),
                        scopeAdapterCaptor.capture());

        JavaResourceAdapter capturedAdapter = scopeAdapterCaptor.getValue();
        assertThat(capturedAdapter).isNotSameAs(rootAdapter);
        assertThat(
                        capturedAdapter.getResource(
                                "conn", ResourceType.EMBEDDING_MODEL_CONNECTION.getValue()))
                .isSameAs(childResource);

        executor.eagerMaterialize(ResourceType.AGENT, "child#1");
        verify(interpreter)
                .invoke(
                        EAGER_MATERIALIZE,
                        pythonRunnerContext,
                        ResourceType.AGENT.getValue(),
                        "child#1");

        executor.eagerMaterialize(ResourceType.CHAT_MODEL, null);
        verify(interpreter)
                .invoke(
                        EAGER_MATERIALIZE,
                        pythonRunnerContext,
                        ResourceType.CHAT_MODEL.getValue(),
                        null);
    }

    private static PythonActionExecutor newExecutor(PythonInterpreter interpreter)
            throws Exception {
        return newExecutor(interpreter, null);
    }

    private static PythonActionExecutor newExecutor(
            PythonInterpreter interpreter, PythonRunnerContextImpl runnerContext) throws Exception {
        return new PythonActionExecutor(
                newInterpreterManager(interpreter), null, null, runnerContext, "test-job");
    }

    private static TestFixture createOpenedExecutor() throws Exception {
        PythonInterpreter interpreter = mockInterpreter();
        PythonRunnerContextImpl runnerContext = mock(PythonRunnerContextImpl.class);
        JavaResourceAdapter resourceAdapter = mock(JavaResourceAdapter.class);
        PyObject asyncThreadPool = mock(PyObject.class);
        PyObject runnerContextObject = mock(PyObject.class);
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        String planJson = new ObjectMapper().writeValueAsString(plan);
        String jobIdentifier = "job-1";

        when(interpreter.invoke(
                        CREATE_ASYNC_THREAD_POOL,
                        plan.getConfig().get(AgentExecutionOptions.NUM_ASYNC_THREADS)))
                .thenReturn(asyncThreadPool);
        when(interpreter.invoke(
                        CREATE_FLINK_RUNNER_CONTEXT,
                        runnerContext,
                        planJson,
                        asyncThreadPool,
                        resourceAdapter))
                .thenReturn(runnerContextObject);

        PythonActionExecutor executor =
                new PythonActionExecutor(
                        newInterpreterManager(interpreter),
                        plan,
                        resourceAdapter,
                        runnerContext,
                        jobIdentifier);
        executor.open();
        return new TestFixture(interpreter, asyncThreadPool, runnerContextObject, executor);
    }

    private static PythonInterpreterManager newInterpreterManager(PythonInterpreter interpreter) {
        return new PythonInterpreterManager(
                interpreter,
                () -> {
                    throw new AssertionError("unexpected worker interpreter");
                },
                ignored -> {});
    }

    private static final class TestFixture {
        private final PythonInterpreter interpreter;
        private final PyObject asyncThreadPool;
        private final PyObject runnerContextObject;
        private final PythonActionExecutor executor;

        private TestFixture(
                PythonInterpreter interpreter,
                PyObject asyncThreadPool,
                PyObject runnerContextObject,
                PythonActionExecutor executor) {
            this.interpreter = interpreter;
            this.asyncThreadPool = asyncThreadPool;
            this.runnerContextObject = runnerContextObject;
            this.executor = executor;
        }
    }
}
