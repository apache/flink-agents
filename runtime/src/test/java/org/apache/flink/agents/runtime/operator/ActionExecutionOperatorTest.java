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
package org.apache.flink.agents.runtime.operator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.EventContext;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.configuration.ActionStateStoreOptions;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.MemoryRef;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.event.AgentRunBeginEvent;
import org.apache.flink.agents.api.event.ShortTermWriteEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.listener.EventListener;
import org.apache.flink.agents.api.logger.LoggerType;
import org.apache.flink.agents.api.logger.TraceLogLevel;
import org.apache.flink.agents.api.logger.TraceLogOptions;
import org.apache.flink.agents.api.logger.TraceLogTarget;
import org.apache.flink.agents.api.logger.TraceLogger;
import org.apache.flink.agents.api.logger.TraceLoggerConfig;
import org.apache.flink.agents.api.logger.TraceLoggerFactory;
import org.apache.flink.agents.api.logger.TraceLoggerOpenParams;
import org.apache.flink.agents.api.memory.MemorySet;
import org.apache.flink.agents.api.resource.PythonResourceDescriptor;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.trace.ExecutionReporter;
import org.apache.flink.agents.api.trace.TraceContext;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.plan.actions.ToolCallAction;
import org.apache.flink.agents.plan.actions.Utils;
import org.apache.flink.agents.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.PythonSerializableResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agents.plan.tools.FunctionTool;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.ActionStateKeyEncoder;
import org.apache.flink.agents.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agents.runtime.actionstate.ActionStateUtil;
import org.apache.flink.agents.runtime.actionstate.CallResult;
import org.apache.flink.agents.runtime.actionstate.InMemoryActionStateStore;
import org.apache.flink.agents.runtime.actionstate.KafkaActionStateStore;
import org.apache.flink.agents.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agents.runtime.async.ContinuationContext;
import org.apache.flink.agents.runtime.context.JavaRunnerContextImpl;
import org.apache.flink.agents.runtime.context.RunnerContextImpl;
import org.apache.flink.agents.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agents.runtime.memory.Mem0LongTermMemory;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionContextLifecycle;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionCoordinator;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionLock;
import org.apache.flink.agents.runtime.operator.parallel.ParallelExecutionTask;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agents.runtime.tracelog.FileTraceLogger;
import org.apache.flink.agents.runtime.tracelog.Slf4jTraceLogger;
import org.apache.flink.agents.runtime.tracelog.TraceLogWriter;
import org.apache.flink.agents.runtime.utils.RuntimeIdentity;
import org.apache.flink.agents.runtime.utils.ToolCallTestModel;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ListStateDescriptor;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.base.LongSerializer;
import org.apache.flink.api.common.typeutils.base.StringSerializer;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.runtime.state.KeyGroupRangeAssignment;
import org.apache.flink.runtime.state.PartitionableListState;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.api.operators.StreamOperatorStateHandler;
import org.apache.flink.streaming.api.watermark.Watermark;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.runtime.tasks.mailbox.TaskMailbox;
import org.apache.flink.streaming.util.AbstractStreamOperatorTestHarness;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.function.ThrowingRunnable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import pemja.core.PythonInterpreter;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;

import static org.apache.flink.agents.runtime.python.utils.PythonInterpreterTestUtils.mockInterpreter;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;

/** Tests for {@link ActionExecutionOperator}. */
public class ActionExecutionOperatorTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @BeforeEach
    void resetReconcilableFixtures() {
        TestAgent.resetReconcilableRecoveryFixture();
        TestAgent.resetMixedRecoveryFixture();
        TestAgent.FOLLOWING_ACTION_EXECUTED.set(false);
        RecordingTraceLogger.reset();
        TraceLoggerFactory.registerFactory(LoggerType.SLF4J, config -> new RecordingTraceLogger());
    }

    @AfterEach
    void restoreTraceLoggerFactory() {
        TraceLoggerFactory.registerFactory(LoggerType.SLF4J, Slf4jTraceLogger::new);
    }

    @Test
    void testExecuteAgent() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(0L));
            operator.waitInFlightEventsFinished();
            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(2L);

            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();
            recordOutput = (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(2);
            assertThat(recordOutput.get(1).getValue()).isEqualTo(4L);
        }
    }

    /**
     * The default store must derive key identity from the serializer of the operator's keyed-state
     * backend. A generic serializer would give the same key a different identity than keyed state.
     */
    @Test
    void testDefaultStoreUsesKeyedStateBackendSerializer() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(ActionStateStoreOptions.BACKEND, "kafka");
        AtomicReference<ActionStateKeyEncoder> capturedEncoder = new AtomicReference<>();

        try (MockedConstruction<KafkaActionStateStore> stores =
                        mockConstruction(
                                KafkaActionStateStore.class,
                                (store, context) ->
                                        capturedEncoder.set(
                                                (ActionStateKeyEncoder)
                                                        context.arguments().get(1)));
                KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                        new KeyedOneInputStreamOperatorTestHarness<>(
                                new ActionExecutionOperatorFactory(
                                        TestAgent.getAgentPlanWithConfig(config), true),
                                (KeySelector<Long, Long>) value -> value,
                                TypeInformation.of(Long.class))) {
            testHarness.open();

            assertThat(stores.constructed()).hasSize(1);
            String identity = capturedEncoder.get().generateBusinessKeyIdentity(7L);
            assertThat(identity)
                    .isEqualTo(
                            new ActionStateKeyEncoder(1, LongSerializer.INSTANCE)
                                    .generateBusinessKeyIdentity(7L));
            assertThat(identity)
                    .isNotEqualTo(
                            new ActionStateKeyEncoder(
                                            1,
                                            TypeInformation.of(Object.class)
                                                    .createSerializer(new SerializerConfigImpl()))
                                    .generateBusinessKeyIdentity(7L));
        }
    }

    @Test
    void testJavaEventAttachmentsAreOffloadedAndResolvedBetweenActions() throws Exception {
        AgentPlan agentPlan = TestAgent.getEventAttachmentAgentPlan();
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            List<Event> eventsAtSendBoundary = new ArrayList<>();
            operator.getEventRouter()
                    .addEventListener(
                            (context, event) -> {
                                if (TestAgent.ATTACHMENT_EVENT_TYPE.equals(event.getType())) {
                                    eventsAtSendBoundary.add(event);
                                }
                            });

            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();

            assertThat(eventsAtSendBoundary).hasSize(1);
            Event runtimeEvent = eventsAtSendBoundary.get(0);
            Object reference = runtimeEvent.getAttachment(TestAgent.ATTACHMENT_KEY);
            assertThat(reference).isInstanceOf(MemoryRef.class);
            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput).hasSize(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(Map.of("value", 1L));
        }
    }

    private static KeyedOneInputStreamOperatorTestHarness<String, String, Object> chatHarness(
            boolean parallel) throws Exception {
        AgentPlan plan = SubgraphParallelExecutionTest.chatPlan();
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new ActionExecutionOperatorFactory<>(plan, true),
                value -> value,
                TypeInformation.of(String.class));
    }

    @Test
    @Timeout(30)
    void restoredCallerAndChatActionsBindTheirTaskKey() throws Exception {
        OperatorSubtaskState snapshot;
        try (var harness = chatHarness(false)) {
            harness.open();
            harness.processElement(new StreamRecord<>("hello"));
            snapshot = harness.snapshot(1L, 1L);
        }

        try (var harness = chatHarness(true)) {
            harness.initializeState(snapshot);
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) harness.getOperator();
            Set<String> preparedActions = ConcurrentHashMap.newKeySet();
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        @Override
                        public void onActionPrepared(ActionTask task) {
                            assertThat(task.getKey()).isEqualTo("hello");
                            assertThat(task.getRunnerContext().getRecordKey())
                                    .isSameAs(task.getKey());
                            preparedActions.add(task.getAction().getName());
                        }
                    });
            harness.open();
            operator.waitInFlightEventsFinished();
            assertThat(preparedActions).contains("chatCaller", "chat_model_action");
            assertThat(harness.extractOutputValues()).containsExactly("answer:hello");
        } finally {
            snapshot.discardState();
        }
    }

    @Test
    @Timeout(30)
    void idleRunnerReleasesSubgraphBootstrapDispatcher() throws Exception {
        try (var harness = chatHarness(true)) {
            harness.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) harness.getOperator();
            AtomicReference<RunnerContextImpl> runner = new AtomicReference<>();
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        @Override
                        public void onActionFinished(ActionTask task) {
                            runner.set(task.getRunnerContext());
                        }
                    });

            harness.processElement(new StreamRecord<>("hello"));
            operator.waitInFlightEventsFinished();

            assertThat(harness.extractOutputValues()).containsExactly("answer:hello");
            assertThat(runner.get())
                    .hasFieldOrPropertyWithValue("subgraphBootstrapDispatcher", null);
        }
    }

    @Test
    @Timeout(30)
    void bootstrapDispatchFailureFailsTheUnfinishedCallerOnce() throws Exception {
        try (var harness = chatHarness(true)) {
            harness.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) harness.getOperator();
            List<String> failures = new CopyOnWriteArrayList<>();
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        @Override
                        public void onActionFailed(ActionTask task, Throwable error) {
                            failures.add(task.getAction().getName());
                        }
                    });
            operator.getEventRouter()
                    .addEventListener(
                            (context, event) -> {
                                if (event instanceof SubgraphEvent
                                        && ((SubgraphEvent) event).isBootstrap()) {
                                    throw new IllegalStateException("bootstrap failed");
                                }
                            });
            harness.processElement(new StreamRecord<>("hello"));
            assertThatThrownBy(operator::waitInFlightEventsFinished)
                    .hasRootCauseMessage("bootstrap failed");
            assertThat(failures).containsExactly("chatCaller");
        }
    }

    @Test
    void contextKeyResolutionFailureMarksInputEventFailed() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<FailingContextKey, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(false), true),
                        (KeySelector<Long, FailingContextKey>) value -> FailingContextKey.INSTANCE,
                        TypeInformation.of(FailingContextKey.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            assertThatThrownBy(() -> testHarness.processElement(new StreamRecord<>(1L)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("context key conversion failed");

            Field metricGroupField = ActionExecutionOperator.class.getDeclaredField("metricGroup");
            metricGroupField.setAccessible(true);
            FlinkAgentsMetricGroupImpl metricGroup =
                    (FlinkAgentsMetricGroupImpl) metricGroupField.get(operator);
            assertThat(metricGroup.getCounter("numOfInputRunsFailed").getCount()).isEqualTo(1L);
        }
    }

    @Test
    void shouldEnableParallelExecutionWithoutCoroutineOnlyForJdk11AllJavaAgents() throws Exception {
        AgentPlan allJava = TestAgent.getAgentPlan(false);
        AgentPlan pythonOnly = TestAgent.getPythonOnlyAgentPlan();
        AgentPlan mixed = TestAgent.getMixedJavaPythonAgentPlan();

        assertThat(
                        ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                allJava, false))
                .isTrue();
        assertThat(
                        ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                allJava, true))
                .isFalse();
        assertThat(
                        ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                pythonOnly, false))
                .isFalse();
        assertThat(
                        ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                mixed, false))
                .isFalse();

        // The explicit fallback switch turns the engine off even for eligible plans.
        AgentConfiguration disabled = new AgentConfiguration();
        disabled.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        AgentPlan allJavaDisabled = TestAgent.getSingleAsyncAgentPlan(disabled);
        assertThat(
                        ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                allJavaDisabled, false))
                .isFalse();
    }

    @Test
    void pythonResourcesRequireAsyncCompatibleFlinkForParallelExecution() throws Exception {
        AgentPlan allJava = TestAgent.getAgentPlan(false);
        PythonResourceProvider pythonChatModel =
                new PythonResourceProvider(
                        "python-chat-model",
                        ResourceType.CHAT_MODEL,
                        new PythonResourceDescriptor(
                                "test.module", "TestChatModel", new HashMap<>()));
        Map<String, ResourceProvider> chatModels = new HashMap<>();
        chatModels.put("python-chat-model", pythonChatModel);
        Map<ResourceType, Map<String, ResourceProvider>> resourceProviders = new HashMap<>();
        resourceProviders.put(ResourceType.CHAT_MODEL, chatModels);
        AgentPlan planWithPythonResource =
                new AgentPlan(allJava.getActions(), resourceProviders, allJava.getConfig());

        try (MockedStatic<Utils> utils = mockStatic(Utils.class)) {
            utils.when(Utils::supportAsync).thenReturn(false);
            assertThat(
                            ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                    allJava, false))
                    .isTrue();
            assertThat(
                            ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                    planWithPythonResource, false))
                    .isFalse();

            utils.when(Utils::supportAsync).thenReturn(true);
            assertThat(
                            ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                    planWithPythonResource, false))
                    .isTrue();
        }
    }

    /** A Python tool arrives as a serializable provider, which the screen must catch too. */
    @Test
    void pythonSerializableResourcesAlsoRequireAsyncCompatibleFlinkForParallelExecution()
            throws Exception {
        AgentPlan allJava = TestAgent.getAgentPlan(false);
        PythonSerializableResourceProvider pythonTool =
                new PythonSerializableResourceProvider(
                        "python-tool",
                        ResourceType.TOOL,
                        "test.module",
                        "FunctionTool",
                        new HashMap<>());
        Map<String, ResourceProvider> tools = new HashMap<>();
        tools.put("python-tool", pythonTool);
        Map<ResourceType, Map<String, ResourceProvider>> resourceProviders = new HashMap<>();
        resourceProviders.put(ResourceType.TOOL, tools);
        AgentPlan planWithPythonSerializableResource =
                new AgentPlan(allJava.getActions(), resourceProviders, allJava.getConfig());

        try (MockedStatic<Utils> utils = mockStatic(Utils.class)) {
            utils.when(Utils::supportAsync).thenReturn(false);
            assertThat(
                            ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                    planWithPythonSerializableResource, false))
                    .isFalse();

            utils.when(Utils::supportAsync).thenReturn(true);
            assertThat(
                            ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                    planWithPythonSerializableResource, false))
                    .isTrue();
        }
    }

    @Test
    void pythonChromaResourceCanUseParallelExecutionWithAsyncCompatibleFlink() throws Exception {
        AgentPlan allJava = TestAgent.getAgentPlan(false);
        PythonResourceProvider pythonChromaVectorStore =
                new PythonResourceProvider(
                        "python-chroma-vector-store",
                        ResourceType.VECTOR_STORE,
                        PythonResourceDescriptor.Builder.newBuilder(
                                        ResourceName.VectorStore.Python.CHROMA_VECTOR_STORE)
                                .build());
        Map<String, ResourceProvider> vectorStores = new HashMap<>();
        vectorStores.put("python-chroma-vector-store", pythonChromaVectorStore);
        Map<ResourceType, Map<String, ResourceProvider>> resourceProviders = new HashMap<>();
        resourceProviders.put(ResourceType.VECTOR_STORE, vectorStores);
        AgentPlan planWithPythonChroma =
                new AgentPlan(allJava.getActions(), resourceProviders, allJava.getConfig());

        try (MockedStatic<Utils> utils = mockStatic(Utils.class)) {
            utils.when(Utils::supportAsync).thenReturn(true);
            assertThat(
                            ActionExecutionOperator.shouldEnableParallelExecutionWithoutCoroutine(
                                    planWithPythonChroma, false))
                    .isTrue();
        }
    }

    @Test
    void testSameKeyDataAreProcessedInOrder() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Process input data 1 with key 0
            testHarness.processElement(new StreamRecord<>(0L));
            // Process input data 2, which has the same key (0)
            testHarness.processElement(new StreamRecord<>(0L));
            // Since both pieces of data share the same key, we should consolidate them: input
            // data 2 is queued behind input data 1. Resident workers run the tasks and the
            // worker-completion path drains the same-key queue in order; wait for it to finish.
            operator.waitInFlightEventsFinished();
            // Once the queued inputs finish in order, we should get two output results.
            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(2);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(2L);
            assertThat(recordOutput.get(1).getValue()).isEqualTo(2L);
        }
    }

    @Test
    void testDifferentKeyDataCanRunConcurrently() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();

            // Process input data 1 with key 0
            testHarness.processElement(new StreamRecord<>(0L));
            // Process input data 2, which has the different key (1)
            testHarness.processElement(new StreamRecord<>(1L));
            // Since the two input data items have different keys, they can be processed in parallel
            // by resident workers. Worker completion is asynchronous, so wait for the execution to
            // drain instead of assuming both completions are queued at the same instant.
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            operator.waitInFlightEventsFinished();
            // Once both action chains are completed, we should receive two output data items, each
            // corresponding to one of the original inputs.
            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(2);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(2L);
            assertThat(recordOutput.get(1).getValue()).isEqualTo(4L);
        }
    }

    @Test
    @Timeout(15)
    void sameKeySiblingActionsEnterAsyncStageTogether() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        TestAgent.resetSiblingParallelFixture();
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getSiblingParallelAgentPlan(config), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            testHarness.processElement(new StreamRecord<>(0L));
            // Resident workers pull and run both sibling tasks autonomously once the input is
            // admitted; wait until both have entered their async stage.

            try {
                assertThat(TestAgent.BOTH_SIBLING_ASYNC_STARTED.await(5, TimeUnit.SECONDS))
                        .isTrue();
            } finally {
                TestAgent.SIBLING_ACTION_A_ALLOW.countDown();
                TestAgent.SIBLING_ACTION_B_ALLOW.countDown();
                ((ActionExecutionOperator<Long, Object>) testHarness.getOperator())
                        .waitInFlightEventsFinished();
            }
        }
    }

    @Test
    @Timeout(15)
    void sameKeySiblingResultsCommitInSubmissionOrder() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        TestAgent.resetSiblingParallelFixture();
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getSiblingParallelAgentPlan(config), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            testHarness.processElement(new StreamRecord<>(0L));
            // Resident workers pull and run both sibling tasks autonomously; wait until both have
            // entered their async stage.
            assertThat(TestAgent.BOTH_SIBLING_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();

            TestAgent.SIBLING_ACTION_B_ALLOW.countDown();
            assertThat(TestAgent.SIBLING_B_ACTION_RETURNING.await(5, TimeUnit.SECONDS)).isTrue();
            testHarness.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
            assertThat(testHarness.getRecordOutput()).isEmpty();

            TestAgent.SIBLING_ACTION_A_ALLOW.countDown();
            operator.waitInFlightEventsFinished();
            List<StreamRecord<Object>> output =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(output)
                    .extracting(StreamRecord::getValue)
                    .containsExactly("sibling-A", "sibling-B");
        } finally {
            TestAgent.SIBLING_ACTION_A_ALLOW.countDown();
            TestAgent.SIBLING_ACTION_B_ALLOW.countDown();
        }
    }

    @Test
    @Timeout(15)
    void staleCompletionMailAfterFullDrainIsNoOp() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        TestAgent.resetSiblingParallelFixture();
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getSiblingParallelAgentPlan(config), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            testHarness.processElement(new StreamRecord<>(0L));
            assertThat(TestAgent.BOTH_SIBLING_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();

            // Release both siblings: each worker marks its node done and dispatches its own
            // completion mail. A worker's releaseToMain reserves the lock for the mailbox, so
            // interleave mailbox acquire/release cycles (processWatermark) to let the other worker
            // re-acquire and finish — without consuming the queued completion mails. Wait until
            // both mails are queued; at that point both nodes are DONE (markDone precedes the
            // dispatch).
            TestAgent.SIBLING_ACTION_A_ALLOW.countDown();
            TestAgent.SIBLING_ACTION_B_ALLOW.countDown();
            long watermark = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (testHarness.getTaskMailbox().size() < 2) {
                assertThat(System.nanoTime() < deadline)
                        .as("timed out waiting for both completion mails")
                        .isTrue();
                testHarness.processWatermark(new Watermark(watermark++));
                Thread.sleep(5);
            }

            // The first completion mail finds both nodes DONE, drains and commits both in
            // taskIndex order, drops the key group, and retires the input.
            testHarness.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
            List<StreamRecord<Object>> output =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(output)
                    .extracting(StreamRecord::getValue)
                    .containsExactly("sibling-A", "sibling-B");

            // The second (stale) completion mail sees no group and commits nothing; it must be a
            // no-op rather than attempt to retire the already-retired input.
            testHarness.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();

            assertThat(
                            ((ActionExecutionOperator<Long, Object>) testHarness.getOperator())
                                    .getOperatorStateManager()
                                    .getProcessingKeys())
                    .isEmpty();
        } finally {
            TestAgent.SIBLING_ACTION_A_ALLOW.countDown();
            TestAgent.SIBLING_ACTION_B_ALLOW.countDown();
        }
    }

    @Test
    void openRejectsNonPositiveNumAsyncThreads() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 0);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getAgentPlanWithConfig(config, false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            assertThatThrownBy(testHarness::open)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("num-async-threads");
        }
    }

    @Test
    void openRejectsNonPositiveMaxInFlightInputRecords() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, 0);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getAgentPlanWithConfig(config, false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            assertThatThrownBy(testHarness::open)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max-in-flight-input-records");
        }
    }

    @Test
    @Timeout(10)
    void parallelEngineRetiresInputWithoutTriggeredActions() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 1);
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, 1);
        AgentPlan agentPlan = new AgentPlan(new HashMap<>(), new HashMap<>(), config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();

            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
            assertThat(testHarness.getRecordOutput()).isEmpty();

            testHarness.processElement(new StreamRecord<>(2L));
            operator.waitInFlightEventsFinished();
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
            assertThat(testHarness.getRecordOutput()).isEmpty();
        }
    }

    @Test
    @Timeout(10)
    void nonParallelEnginesProcessInputQueuedBehindInputWithoutTriggeredActions() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        Action action =
                new Action(
                        "pending-events-single",
                        new JavaFunction(
                                TestAgent.class,
                                "pendingEventsSingleAction",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        Collections.singletonList("type == EventType.InputEvent && input != 2"));
        Map<String, Action> actions = new HashMap<>();
        actions.put(action.getName(), action);
        AgentPlan agentPlan = new AgentPlan(actions, new HashMap<>(), config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> 0L,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Inputs 2 and 3 queue behind input 1 for the same key; input 2 triggers no Actions.
            testHarness.processElement(new StreamRecord<>(1L));
            testHarness.processElement(new StreamRecord<>(2L));
            testHarness.processElement(new StreamRecord<>(3L));
            operator.endInput();
            operator.waitInFlightEventsFinished();

            assertThat(testHarness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly("single-1", "single-3");
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
        }
    }

    @Test
    @Timeout(10)
    void nonParallelEnginesRetireInputsWithoutTriggeredActions() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, 1);
        AgentPlan agentPlan = new AgentPlan(new HashMap<>(), new HashMap<>(), config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Retire the first input while waiting for room to admit the second.
            testHarness.processElement(new StreamRecord<>(1L));
            testHarness.processElement(new StreamRecord<>(2L));
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).containsExactly(2L);
            operator.waitInFlightEventsFinished();

            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
            assertThat(testHarness.getRecordOutput()).isEmpty();
        }
    }

    @Test
    @Timeout(10)
    void nonParallelEnginesProcessRecordAdmittedAtInFlightLimitUnderItsOwnKey() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, 1);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getAgentPlanWithConfig(config), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            List<Object> recordStartKeys = new CopyOnWriteArrayList<>();
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        @Override
                        public void onRecordStart(Object key) {
                            recordStartKeys.add(key);
                        }
                    });

            // While the second record waits, the first record's mails set the current key to 1L.
            testHarness.processElement(new StreamRecord<>(1L));
            testHarness.processElement(new StreamRecord<>(2L));
            assertThat(testHarness.getRecordOutput()).isNotEmpty();
            operator.waitInFlightEventsFinished();

            assertThat(recordStartKeys).containsExactly(1L, 2L);
        }
    }

    @Test
    @Timeout(10)
    void nonParallelEnginesKeepKeyBusyUntilNoActionInputRetires() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, 2);
        AgentPlan agentPlan = new AgentPlan(new HashMap<>(), new HashMap<>(), config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> 0L,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // The second input queues behind the first, which triggers no Actions.
            testHarness.processElement(new StreamRecord<>(1L));
            testHarness.processElement(new StreamRecord<>(2L));
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).containsExactly(0L);

            operator.waitInFlightEventsFinished();
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
        }
    }

    @Test
    @Timeout(10)
    void nonParallelEnginesAssignPrioritiesByRecordStartThenFirstDispatch() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getAgentPlanWithConfig(config), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            List<String> priorities = new CopyOnWriteArrayList<>();
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        @Override
                        public void onActionPrepared(ActionTask task) {
                            ContinuationContext context =
                                    ((JavaRunnerContextImpl) task.getRunnerContext())
                                            .getContinuationContext();
                            priorities.add(
                                    task.action.getName()
                                            + " "
                                            + context.getRecordIndex()
                                            + "/"
                                            + context.getTaskIndex());
                        }
                    });

            // action1 handles the input and sends the event that triggers action2.
            testHarness.processElement(new StreamRecord<>(1L));
            testHarness.processElement(new StreamRecord<>(2L));
            operator.waitInFlightEventsFinished();

            assertThat(priorities)
                    .containsExactlyInAnyOrder(
                            "action1 0/0", "action2 0/1", "action1 1/0", "action2 1/1");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    @Timeout(10)
    void nonParallelEnginesAdvancePastPendingInputWithoutTriggeredActions(int maxInFlight)
            throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, maxInFlight);
        Action action =
                new Action(
                        "pending-events-single",
                        new JavaFunction(
                                TestAgent.class,
                                "pendingEventsSingleAction",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        Collections.singletonList("type == EventType.InputEvent && input != 2"));
        Map<String, Action> actions = new HashMap<>();
        actions.put(action.getName(), action);
        AgentPlan agentPlan = new AgentPlan(actions, new HashMap<>(), config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> 0L,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Input 2 triggers no Actions; input 3 must still run after it.
            testHarness.processElement(new StreamRecord<>(1L));
            testHarness.processElement(new StreamRecord<>(2L));
            testHarness.processElement(new StreamRecord<>(3L));
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).containsExactly(0L);

            operator.endInput();
            operator.waitInFlightEventsFinished();

            assertThat(testHarness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly("single-1", "single-3");
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false,2", "false,true,2", "true,false,2", "true,true,2", "false,false,"})
    @Timeout(10)
    void inputLimitCountsBothActiveAndQueuedRecords(
            boolean parallel, boolean sameKey, Integer configuredLimit) throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        if (configuredLimit != null) {
            config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, configuredLimit);
        }
        int limit = config.get(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                TestAgent.getPendingEventsSingleActionPlan(config), true),
                        (KeySelector<Long, Long>) value -> sameKey ? 0L : value,
                        TypeInformation.of(Long.class))) {
            harness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) harness.getOperator();
            List<String> expected = new ArrayList<>();
            for (long input = 1; input <= limit; input++) {
                harness.processElement(new StreamRecord<>(input));
                expected.add("single-" + input);
            }
            assertThat(harness.getRecordOutput()).isEmpty();

            // At capacity, admission must run completion mails to free a slot, even when
            // the second record is queued behind the first for the same key.
            harness.processElement(new StreamRecord<>(limit + 1L));
            expected.add("single-" + (limit + 1));
            assertThat(harness.getRecordOutput()).isNotEmpty();
            operator.waitInFlightEventsFinished();
            assertThat(harness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactlyInAnyOrderElementsOf(expected);
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
        }
    }

    @Test
    @Timeout(30)
    void backpressureBlocksAdmissionAtCapAndReleasesOnRetirement() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        TestAgent.resetSingleAsyncFixture();
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, 2);

        Thread releaser = null;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getSingleAsyncAgentPlan(config), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Fill the in-flight cap with two records whose actions park in the async stage.
            testHarness.processElement(new StreamRecord<>(1L));
            testHarness.processElement(new StreamRecord<>(2L));
            assertThat(TestAgent.SINGLE_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();

            AtomicBoolean retirementReleased = new AtomicBoolean();
            releaser =
                    new Thread(
                            () -> {
                                try {
                                    Thread.sleep(500);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                retirementReleased.set(true);
                                TestAgent.SINGLE_ASYNC_ALLOW.countDown();
                            });
            releaser.setDaemon(true);
            releaser.start();

            // At the cap, admission must block inside processElement until a record retires.
            testHarness.processElement(new StreamRecord<>(3L));
            assertThat(retirementReleased.get()).isTrue();

            operator.waitInFlightEventsFinished();
            List<StreamRecord<Object>> output =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(output)
                    .extracting(StreamRecord::getValue)
                    .containsExactlyInAnyOrder(2L, 4L, 6L);
        } finally {
            TestAgent.SINGLE_ASYNC_ALLOW.countDown();
            if (releaser != null) {
                releaser.join();
            }
        }
    }

    @Test
    @Timeout(30)
    void restoreRebuildsInFlightBudgetFromProcessingKeysAndPendingEvents() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        TestAgent.resetSingleAsyncFixture();
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, 2);
        OperatorSubtaskState snapshot;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> original =
                singleAsyncHarness(config)) {
            original.open();
            original.processElement(new StreamRecord<>(21L));
            assertThat(TestAgent.SINGLE_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();
            original.processElement(new StreamRecord<>(21L));
            // One pulled task and one buffered input both consume the admission budget.
            snapshot = original.snapshot(1L, 1L);
        } finally {
            TestAgent.SINGLE_ASYNC_ALLOW.countDown();
        }

        TestAgent.resetSingleAsyncFixture();
        Thread releaser = null;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restored =
                singleAsyncHarness(config)) {
            restored.initializeState(snapshot);
            restored.open();
            assertThat(TestAgent.SINGLE_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();
            AtomicBoolean released = new AtomicBoolean();
            releaser =
                    new Thread(
                            () -> {
                                try {
                                    Thread.sleep(500);
                                    released.set(true);
                                    TestAgent.SINGLE_ASYNC_ALLOW.countDown();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            });
            releaser.start();
            restored.processElement(new StreamRecord<>(22L));
            assertThat(released.get()).isTrue();
            ((ActionExecutionOperator<?, ?>) restored.getOperator()).waitInFlightEventsFinished();
            assertThat(restored.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactlyInAnyOrder(42L, 42L, 44L);
        } finally {
            TestAgent.SINGLE_ASYNC_ALLOW.countDown();
            if (releaser != null) {
                releaser.join();
            }
        }
    }

    @Test
    @Timeout(30)
    void checkpointAbortDoesNotFailOrPauseInFlightAction() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        TestAgent.resetSingleAsyncFixture();
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness =
                singleAsyncHarness(new AgentConfiguration())) {
            harness.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) harness.getOperator();
            harness.processElement(new StreamRecord<>(21L));
            assertThat(TestAgent.SINGLE_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();
            harness.processElement(new StreamRecord<>(21L));
            operator.prepareSnapshotPreBarrier(1L);
            harness.snapshot(1L, 1L);
            operator.notifyCheckpointAborted(1L);
            operator.prepareSnapshotPreBarrier(2L);
            harness.snapshot(2L, 2L);
            assertThat(harness.getRecordOutput()).isEmpty();
            TestAgent.SINGLE_ASYNC_ALLOW.countDown();
            operator.waitInFlightEventsFinished();
            assertThat(harness.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly(42L, 42L);
        } finally {
            TestAgent.SINGLE_ASYNC_ALLOW.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(30)
    void checkpointRestoresOnlyUncommittedActions(boolean committed) throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        TestAgent.resetSingleAsyncFixture();
        AgentConfiguration config = new AgentConfiguration();
        OperatorSubtaskState snapshot;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> original =
                singleAsyncHarness(config)) {
            original.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) original.getOperator();
            original.processElement(new StreamRecord<>(31L));
            assertThat(TestAgent.SINGLE_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();
            if (committed) {
                TestAgent.SINGLE_ASYNC_ALLOW.countDown();
                operator.waitInFlightEventsFinished();
            }
            operator.prepareSnapshotPreBarrier(1L);
            snapshot = original.snapshot(1L, 1L);
            assertThat(original.getRecordOutput()).hasSize(committed ? 1 : 0);
        } finally {
            TestAgent.SINGLE_ASYNC_ALLOW.countDown();
        }

        TestAgent.resetSingleAsyncFixture();
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restored =
                singleAsyncHarness(config)) {
            restored.initializeState(snapshot);
            restored.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) restored.getOperator();
            if (!committed) {
                assertThat(TestAgent.SINGLE_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();
                // A second checkpoint while the recovered call waits must still contain it.
                restored.snapshot(2L, 2L);
            }
            TestAgent.SINGLE_ASYNC_ALLOW.countDown();
            operator.waitInFlightEventsFinished();
            assertThat(restored.getRecordOutput()).hasSize(committed ? 0 : 1);
            if (!committed) {
                assertThat(restored.getRecordOutput())
                        .extracting(StreamRecord::getValue)
                        .containsExactly(62L);
            }
            restored.processElement(new StreamRecord<>(32L));
            operator.waitInFlightEventsFinished();
            assertThat(restored.getRecordOutput()).extracting(StreamRecord::getValue).endsWith(64L);
        } finally {
            TestAgent.SINGLE_ASYNC_ALLOW.countDown();
        }
    }

    private KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> singleAsyncHarness(
            AgentConfiguration config) throws Exception {
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new ActionExecutionOperatorFactory(TestAgent.getSingleAsyncAgentPlan(config), true),
                (KeySelector<Long, Long>) value -> value,
                TypeInformation.of(Long.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void restoresInFlightTasksInDispatchOrderBeforeQueuedTasks(boolean rocksDb) throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        // Inspect the restored queue before any mailbox work consumes it, on either JDK.
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        Action action =
                TestAgent.getSingleAsyncAgentPlan(config).getActions().values().iterator().next();
        OperatorSubtaskState snapshot;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> original =
                singleAsyncHarness(config)) {
            original.setStateBackend(
                    rocksDb ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
            original.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) original.getOperator();
            operator.setCurrentKey(1L);
            OperatorStateManager states = operator.getOperatorStateManager();
            // Insert out of order and remove a completed task. Only 2 and 8 should be replayed.
            states.addInFlightActionTask(8, new JavaActionTask(1L, new InputEvent(8L), action, 1));
            states.addInFlightActionTask(2, new JavaActionTask(1L, new InputEvent(2L), action, 1));
            states.addInFlightActionTask(5, new JavaActionTask(1L, new InputEvent(5L), action, 1));
            states.removeInFlightActionTask(5);
            states.addActionTask(new JavaActionTask(1L, new InputEvent(10L), action, 1));
            states.addActionTask(new JavaActionTask(1L, new InputEvent(11L), action, 1));
            // A key with no queued tasks must also be found by the recovery scan.
            operator.setCurrentKey(2L);
            states.addInFlightActionTask(0, new JavaActionTask(2L, new InputEvent(20L), action, 1));
            snapshot = original.snapshot(1L, 1L);
        }
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restored =
                singleAsyncHarness(config)) {
            restored.setStateBackend(
                    rocksDb ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
            restored.initializeState(snapshot);
            restored.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) restored.getOperator();
            operator.setCurrentKey(1L);
            OperatorStateManager states = operator.getOperatorStateManager();
            List<Object> inputs = new ArrayList<>();
            while (states.hasMoreActionTasks()) {
                inputs.add(InputEvent.fromEvent(states.pollNextActionTask().getEvent()).getInput());
            }
            assertThat(inputs).containsExactly(2L, 8L, 10L, 11L);
            operator.setCurrentKey(2L);
            assertThat(InputEvent.fromEvent(states.pollNextActionTask().getEvent()).getInput())
                    .isEqualTo(20L);
            assertThat(states.hasMoreActionTasks()).isFalse();
            snapshot = restored.snapshot(2L, 2L);
        }
        // The merge cleared the in-flight map: restoring again must not resurrect consumed tasks.
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restored =
                singleAsyncHarness(config)) {
            restored.setStateBackend(
                    rocksDb ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
            restored.initializeState(snapshot);
            restored.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) restored.getOperator();
            operator.setCurrentKey(1L);
            assertThat(operator.getOperatorStateManager().hasMoreActionTasks()).isFalse();
            operator.setCurrentKey(2L);
            assertThat(operator.getOperatorStateManager().hasMoreActionTasks()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(30)
    void queuedInputEventSurvivesRepeatedRestore(boolean withStore) throws Exception {
        // The parallel engine is off here, as it always is on JDK 21. Restored keys then resume
        // only when their kick mails run, so nothing executes before the final drain.
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        AgentPlan agentPlan = TestAgent.getAgentPlanWithConfig(config);
        InMemoryActionStateStore store = withStore ? new InMemoryActionStateStore(false) : null;
        TestAgent.ACTION1_CALL_COUNTER.set(0);
        TestAgent.ACTION2_CALL_COUNTER.set(0);

        OperatorSubtaskState snapshot;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> original =
                moduloTenKeyHarness(agentPlan, store)) {
            original.open();
            original.processElement(new StreamRecord<>(1L));
            // Same key as 1, so it waits in pendingInputEvents behind 1's action task.
            original.processElement(new StreamRecord<>(11L));
            original.processElement(new StreamRecord<>(2L));
            snapshot = original.snapshot(1L, 1L);
        }
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restored =
                moduloTenKeyHarness(agentPlan, store)) {
            restored.initializeState(snapshot);
            restored.open();
            // Checkpoint again before the restored kick mails run.
            snapshot = restored.snapshot(2L, 2L);
        }
        assertThat(TestAgent.ACTION1_CALL_COUNTER.get()).isZero();

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restored =
                moduloTenKeyHarness(agentPlan, store)) {
            restored.initializeState(snapshot);
            restored.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) restored.getOperator();
            operator.waitInFlightEventsFinished();

            assertThat(restored.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactlyInAnyOrder(4L, 24L, 6L)
                    .containsSubsequence(4L, 24L);
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
        }
        assertThat(TestAgent.ACTION1_CALL_COUNTER.get()).isEqualTo(3);
        assertThat(TestAgent.ACTION2_CALL_COUNTER.get()).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(30)
    void pendingChainedActionSurvivesRestore(boolean withStore) throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        AgentPlan agentPlan = TestAgent.getAgentPlanWithConfig(config);
        InMemoryActionStateStore store = withStore ? new InMemoryActionStateStore(false) : null;
        TestAgent.ACTION1_CALL_COUNTER.set(0);
        TestAgent.ACTION2_CALL_COUNTER.set(0);

        OperatorSubtaskState snapshot;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> original =
                moduloTenKeyHarness(agentPlan, store)) {
            original.open();
            original.processElement(new StreamRecord<>(1L));
            // Run only action1. Its MiddleEvent leaves action2 queued and tmp in short-term memory.
            original.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
            assertThat(TestAgent.ACTION1_CALL_COUNTER.get()).isEqualTo(1);
            assertThat(TestAgent.ACTION2_CALL_COUNTER.get()).isZero();
            assertThat(original.getRecordOutput()).isEmpty();
            snapshot = original.snapshot(1L, 1L);
        }

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restored =
                moduloTenKeyHarness(agentPlan, store)) {
            restored.initializeState(snapshot);
            restored.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) restored.getOperator();
            operator.waitInFlightEventsFinished();

            assertThat(restored.getRecordOutput())
                    .extracting(StreamRecord::getValue)
                    .containsExactly(4L);
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).isEmpty();
        }
        assertThat(TestAgent.ACTION1_CALL_COUNTER.get()).isEqualTo(1);
        assertThat(TestAgent.ACTION2_CALL_COUNTER.get()).isEqualTo(1);
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> moduloTenKeyHarness(
            AgentPlan agentPlan, InMemoryActionStateStore store) throws Exception {
        return new KeyedOneInputStreamOperatorTestHarness<>(
                new ActionExecutionOperatorFactory<>(agentPlan, true, store),
                (KeySelector<Long, Long>) value -> value % 10,
                TypeInformation.of(Long.class));
    }

    @Test
    @Timeout(15)
    void defaultSingleActionPendingEventsDrainOncePerInput() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getPendingEventsSingleActionPlan(config), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(10L));
            testHarness.processElement(new StreamRecord<>(10L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> output =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(output)
                    .extracting(StreamRecord::getValue)
                    .containsExactly("single-10", "single-10");
        }
    }

    @Test
    @Timeout(15)
    void sameKeySiblingPendingEventsStayBufferedUntilCommitDrainReachesTheirTask()
            throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        TestAgent.resetSiblingParallelFixture();
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getSiblingParallelAgentPlan(config), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(0L));
            assertThat(TestAgent.BOTH_SIBLING_ASYNC_STARTED.await(5, TimeUnit.SECONDS)).isTrue();

            TestAgent.SIBLING_ACTION_B_ALLOW.countDown();
            assertThat(TestAgent.SIBLING_B_ACTION_RETURNING.await(5, TimeUnit.SECONDS)).isTrue();
            testHarness.getTaskMailbox().take(TaskMailbox.MIN_PRIORITY).run();
            assertThat(testHarness.getRecordOutput()).isEmpty();

            TestAgent.SIBLING_ACTION_A_ALLOW.countDown();
            operator.waitInFlightEventsFinished();
            List<StreamRecord<Object>> output =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(output)
                    .extracting(StreamRecord::getValue)
                    .containsExactly("sibling-A", "sibling-B");
        } finally {
            TestAgent.SIBLING_ACTION_A_ALLOW.countDown();
            TestAgent.SIBLING_ACTION_B_ALLOW.countDown();
        }
    }

    @Test
    void testRestoreOnlyResumesKeysOwnedByCurrentSubtask() throws Exception {
        final int maxParallelism = 4;
        final int oldParallelism = 1;
        final int newParallelism = 2;
        final long key = 1L;

        OperatorSubtaskState snapshot;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class),
                        maxParallelism,
                        oldParallelism,
                        0)) {
            testHarness.open();
            testHarness.processElement(new StreamRecord<>(key));
            // The input is now in flight (a processing key), so it is captured by the snapshot.
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) testHarness.getOperator();
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).containsExactly(key);
            ListState<Long> processingKeys =
                    operator.getOperatorStateBackend()
                            .getUnionListState(
                                    new ListStateDescriptor<>(
                                            OperatorStateManager.PROCESSING_KEYS_STATE_NAME,
                                            LongSerializer.INSTANCE));
            assertThat(
                            ((PartitionableListState<Long>) processingKeys)
                                    .getStateMetaInfo()
                                    .getPartitionStateSerializer())
                    .isEqualTo(LongSerializer.INSTANCE);
            snapshot = testHarness.snapshot(1L, 1L);
        }

        int ownerSubtask =
                KeyGroupRangeAssignment.computeOperatorIndexForKeyGroup(
                        maxParallelism,
                        newParallelism,
                        KeyGroupRangeAssignment.assignToKeyGroup(key, maxParallelism));
        int nonOwnerSubtask = 1 - ownerSubtask;

        OperatorSubtaskState ownerState =
                AbstractStreamOperatorTestHarness.repartitionOperatorState(
                        snapshot, maxParallelism, oldParallelism, newParallelism, ownerSubtask);
        OperatorSubtaskState nonOwnerState =
                AbstractStreamOperatorTestHarness.repartitionOperatorState(
                        snapshot, maxParallelism, oldParallelism, newParallelism, nonOwnerSubtask);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> ownerHarness =
                        new KeyedOneInputStreamOperatorTestHarness<>(
                                new ActionExecutionOperatorFactory(
                                        TestAgent.getAgentPlan(false), true),
                                (KeySelector<Long, Long>) value -> value,
                                TypeInformation.of(Long.class),
                                maxParallelism,
                                newParallelism,
                                ownerSubtask);
                KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> nonOwnerHarness =
                        new KeyedOneInputStreamOperatorTestHarness<>(
                                new ActionExecutionOperatorFactory(
                                        TestAgent.getAgentPlan(false), true),
                                (KeySelector<Long, Long>) value -> value,
                                TypeInformation.of(Long.class),
                                maxParallelism,
                                newParallelism,
                                nonOwnerSubtask)) {
            ownerHarness.initializeState(ownerState);
            nonOwnerHarness.initializeState(nonOwnerState);

            ownerHarness.open();
            nonOwnerHarness.open();

            ActionExecutionOperator<?, ?> owner =
                    (ActionExecutionOperator<?, ?>) ownerHarness.getOperator();
            assertThat(owner.getOperatorStateManager().getProcessingKeys()).containsExactly(key);
            assertThat(
                            ((ActionExecutionOperator<Long, Object>) nonOwnerHarness.getOperator())
                                    .getOperatorStateManager()
                                    .getProcessingKeys())
                    .isEmpty();

            OperatorSubtaskState secondCheckpoint =
                    AbstractStreamOperatorTestHarness.repackageState(
                            ownerHarness.snapshot(2L, 2L), nonOwnerHarness.snapshot(2L, 2L));
            OperatorSubtaskState secondRestoreOwnerState =
                    AbstractStreamOperatorTestHarness.repartitionOperatorState(
                            secondCheckpoint,
                            maxParallelism,
                            newParallelism,
                            newParallelism,
                            ownerSubtask);

            try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restoredOwnerHarness =
                    new KeyedOneInputStreamOperatorTestHarness<>(
                            new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(false), true),
                            (KeySelector<Long, Long>) value -> value,
                            TypeInformation.of(Long.class),
                            maxParallelism,
                            newParallelism,
                            ownerSubtask)) {
                restoredOwnerHarness.initializeState(secondRestoreOwnerState);
                restoredOwnerHarness.open();

                ActionExecutionOperator<?, ?> restoredOperator =
                        (ActionExecutionOperator<?, ?>) restoredOwnerHarness.getOperator();
                assertThat(restoredOperator.getOperatorStateManager().getProcessingKeys())
                        .containsExactly(key);
                restoredOperator.waitInFlightEventsFinished();
                assertThat(restoredOwnerHarness.getRecordOutput())
                        .extracting(StreamRecord::getValue)
                        .containsExactly(4L);
                assertThat(restoredOperator.getOperatorStateManager().getProcessingKeys())
                        .isEmpty();
            }
        }
    }

    @Test
    void pendingActionConfigSurvivesRestore() throws Exception {
        final long key = 7L;
        Action configuredAction =
                new Action(
                        "configuredAction",
                        new JavaFunction(
                                TestAgent.class,
                                "action1",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        Collections.singletonList(InputEvent.EVENT_TYPE),
                        Collections.singletonMap("mode", "strict"));
        // Force serial so no worker consumes the queued task before this test inspects it.
        AgentConfiguration serialConfig = new AgentConfiguration();
        serialConfig.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        AgentPlan agentPlan =
                new AgentPlan(
                        Collections.singletonMap(configuredAction.getName(), configuredAction),
                        new HashMap<>(),
                        serialConfig);

        OperatorSubtaskState snapshot;
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            testHarness.processElement(new StreamRecord<>(key));
            // The input is now in flight (a processing key), so it is captured by the snapshot.
            assertThat(
                            ((ActionExecutionOperator<Long, Object>) testHarness.getOperator())
                                    .getOperatorStateManager()
                                    .getProcessingKeys())
                    .containsExactly(key);
            snapshot = testHarness.snapshot(1L, 1L);
        }

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restoredHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            restoredHarness.initializeState(snapshot);
            restoredHarness.open();

            ActionExecutionOperator<Long, Object> restoredOperator =
                    (ActionExecutionOperator<Long, Object>) restoredHarness.getOperator();
            restoredOperator.setCurrentKey(key);
            ActionTask restoredTask =
                    restoredOperator.getOperatorStateManager().pollNextActionTask();

            assertThat(restoredTask).isNotNull();
            assertThat(restoredTask.action.getConfig()).containsEntry("mode", "strict");
        }
    }

    @Test
    void testRestoredActionUsesSameTextualContextKeyForLtmWriteAndCleanup() throws Exception {
        // Force serial so the failing action remains queued until the restored mailbox runs it.
        AgentPlan agentPlan = TestAgent.getFailedActionAfterLtmAgentPlan();
        AgentConfiguration serialConfig = new AgentConfiguration();
        serialConfig.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        agentPlan =
                new AgentPlan(
                        agentPlan.getActions(), agentPlan.getResourceProviders(), serialConfig);
        OperatorSubtaskState snapshot;
        long key = 1L << 32;
        String expectedContextKey = "4294967296";

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            testHarness.processElement(new StreamRecord<>(key));
            // The input is now in flight (a processing key), so it is captured by the snapshot.
            assertThat(
                            ((ActionExecutionOperator<Long, Object>) testHarness.getOperator())
                                    .getOperatorStateManager()
                                    .getProcessingKeys())
                    .containsExactly(key);
            snapshot = testHarness.snapshot(1L, 1L);
        }

        RecordingMem0LongTermMemory ltm = new RecordingMem0LongTermMemory();
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> restoredHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            restoredHarness.initializeState(snapshot);
            restoredHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) restoredHarness.getOperator();
            replaceOperatorLtm(operator, ltm);

            assertThatThrownBy(operator::waitInFlightEventsFinished)
                    .hasCauseInstanceOf(ActionExecutionOperator.ActionTaskExecutionException.class)
                    .rootCause()
                    .hasMessageContaining("first action failed after LTM");

            assertThat(ltm.recordedKeys()).containsExactly(expectedContextKey);
            assertThat(ltm.drainedObservationKeys()).containsExactly(expectedContextKey);
        }
    }

    @Test
    void testMemoryAccessProhibitedOutsideMailboxThread() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(true), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(0L));
            assertThatThrownBy(() -> operator.waitInFlightEventsFinished())
                    .hasCauseInstanceOf(ActionExecutionOperator.ActionTaskExecutionException.class)
                    .rootCause()
                    .hasMessageContaining("Current thread does not own the lock");
        }
    }

    @Test
    void testMailboxSubmittedActionTaskPropagatesErrorAndClosesActionLifecycle() throws Exception {
        AgentPlan basePlan = TestAgent.getLinkageErrorAgentPlan();
        AgentPlan agentPlan =
                new AgentPlan(
                        basePlan.getActions(),
                        basePlan.getResourceProviders(),
                        traceEnabledConfig(),
                        basePlan.getAgentName());

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(0L));
            assertThatThrownBy(() -> operator.waitInFlightEventsFinished())
                    .hasCauseInstanceOf(ActionExecutionOperator.ActionTaskExecutionException.class)
                    .rootCause()
                    .isInstanceOf(NoClassDefFoundError.class)
                    .hasMessageContaining("synthetic missing runtime dependency");
        }

        TraceRecord started =
                findExecutionRecord("linkageErrorAction", TraceRecord.Statuses.STARTED);
        TraceRecord failed = findExecutionRecord("linkageErrorAction", TraceRecord.Statuses.FAILED);
        assertThat(failed.getDurationMs()).isPositive();
        assertThat(failed.getContext().getExecutionId())
                .isEqualTo(started.getContext().getExecutionId());
        assertThat(failed.getAttributes().get("errorType"))
                .isEqualTo(NoClassDefFoundError.class.getName());
    }

    @Test
    void testToolLinkageErrorReportsFailedExecutionAndPropagates() throws Exception {
        AgentPlan basePlan = TestAgent.getLinkageErrorToolAgentPlan();
        AgentPlan agentPlan =
                new AgentPlan(
                        basePlan.getActions(),
                        basePlan.getResourceProviders(),
                        traceEnabledConfig(),
                        basePlan.getAgentName());

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(0L));
            assertThatThrownBy(() -> operator.waitInFlightEventsFinished())
                    .hasCauseInstanceOf(ActionExecutionOperator.ActionTaskExecutionException.class)
                    .rootCause()
                    .isInstanceOf(NoClassDefFoundError.class)
                    .hasMessageContaining("synthetic missing runtime dependency");
        }

        TraceRecord started = findExecutionRecord("linkageErrorTool", TraceRecord.Statuses.STARTED);
        TraceRecord toolFailed =
                findExecutionRecord("linkageErrorTool", TraceRecord.Statuses.FAILED);
        TraceRecord actionFailed =
                findExecutionRecord("tool_call_action", TraceRecord.Statuses.FAILED);
        assertThat(started.getContext().getEntityType())
                .isEqualTo(ExecutionReporter.EntityTypes.TOOL);
        assertThat(toolFailed.getContext().getExecutionId())
                .isEqualTo(started.getContext().getExecutionId());
        assertThat(actionFailed.getContext().getExecutionId())
                .isEqualTo(started.getContext().getParentExecutionId());
        assertThat(toolFailed.getAttributes().get("errorType"))
                .isEqualTo(NoClassDefFoundError.class.getName());
        assertThat(actionFailed.getAttributes().get("errorType"))
                .isEqualTo(NoClassDefFoundError.class.getName());
        assertThat(RecordingTraceLogger.records())
                .filteredOn(
                        record ->
                                started.getContext()
                                        .getExecutionId()
                                        .equals(record.getContext().getExecutionId()))
                .extracting(TraceRecord::getStatus)
                .containsExactly(
                        TraceRecord.Statuses.CREATED,
                        TraceRecord.Statuses.STARTED,
                        TraceRecord.Statuses.FAILED);
    }

    @Test
    void testUnsupportedObservationValueIsSkippedWithoutChangingActionSuccess() throws Exception {
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);
        AgentPlan agentPlan = TestAgent.getBestEffortMemoryObservationPlan();
        try (KeyedOneInputStreamOperatorTestHarness<String, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, String>) String::valueOf,
                        TypeInformation.of(String.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> output =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(output).singleElement().extracting(StreamRecord::getValue).isEqualTo(7L);

            InputEvent lookupEvent = new InputEvent(7L);
            lookupEvent.setOccurrenceId(
                    RuntimeIdentity.deriveRootEventOccurrenceId(
                            ActionStateUtil.generateBusinessKeyIdentity(
                                    "7", StringSerializer.INSTANCE),
                            0L));
            ActionState actionState =
                    actionStateStore.get(
                            "7",
                            0L,
                            agentPlan.getActions().get("bestEffortMemoryObservationAction"),
                            lookupEvent);
            assertThat(actionState).isNotNull();
            assertThat(actionState.getOutputEvents())
                    .filteredOn(ShortTermWriteEvent.class::isInstance)
                    .singleElement()
                    .extracting(event -> ((ShortTermWriteEvent) event).getValue())
                    .isEqualTo(Map.of("valid", 7));
        }
    }

    @Test
    void testFailedActionAfterLtmDiscardsCurrentKeyBeforeRethrowing() throws Exception {
        RecordingMem0LongTermMemory ltm = new RecordingMem0LongTermMemory();
        AgentPlan agentPlan = TestAgent.getFailedActionAfterLtmAgentPlan();
        // Verify the serial drain path: the failing action discards its observation exactly once,
        // and the following same-key action never executes.
        agentPlan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        try (KeyedOneInputStreamOperatorTestHarness<String, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, String>) String::valueOf,
                        TypeInformation.of(String.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            replaceOperatorLtm(operator, ltm);

            testHarness.processElement(new StreamRecord<>(0L));

            assertThatThrownBy(() -> operator.waitInFlightEventsFinished())
                    .hasCauseInstanceOf(ActionExecutionOperator.ActionTaskExecutionException.class)
                    .rootCause()
                    .hasMessageContaining("first action failed after LTM");
            // The public LTM operation ran before the action failed.
            assertThat(ltm.recordedKeys()).containsExactly("0");
            // The common failure boundary explicitly drains this key before rethrowing. Check the
            // same buffer directly rather than duplicating the Python LTM record schema here.
            assertThat(ltm.pendingObservationKeys()).isEmpty();
            assertThat(ltm.drainedObservationKeys()).containsExactly("0");
            assertThat(ltm.drainCallCount()).isEqualTo(1);
            // The failed mailbox task cannot continue to the following action in this operator.
            assertThat(TestAgent.FOLLOWING_ACTION_EXECUTED).isFalse();
        }
    }

    @Test
    void testDiscardFailureDoesNotReplaceActionFailure() throws Exception {
        RecordingMem0LongTermMemory ltm = new RecordingMem0LongTermMemory();
        RuntimeException discardFailure = new RuntimeException("discard failed");
        ltm.failDrainWith(discardFailure);

        AgentPlan agentPlan = TestAgent.getFailedActionAfterLtmAgentPlan();
        // Verify on the serial path that a discard failure is suppressed rather than replacing
        // the original action failure.
        agentPlan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);
        try (KeyedOneInputStreamOperatorTestHarness<String, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, String>) String::valueOf,
                        TypeInformation.of(String.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            replaceOperatorLtm(operator, ltm);

            testHarness.processElement(new StreamRecord<>(0L));
            Throwable thrown = catchThrowable(operator::waitInFlightEventsFinished);

            assertThat(thrown)
                    .hasCauseInstanceOf(ActionExecutionOperator.ActionTaskExecutionException.class)
                    .rootCause()
                    .hasMessageContaining("first action failed after LTM");
            assertThat(findSuppressedFailure(thrown, discardFailure)).isSameAs(discardFailure);
            assertThat(ltm.recordedKeys()).containsExactly("0");
            assertThat(ltm.drainCallCount()).isEqualTo(1);
            assertThat(TestAgent.FOLLOWING_ACTION_EXECUTED).isFalse();
        }
    }

    private static Throwable findSuppressedFailure(Throwable failure, Throwable expected) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            for (Throwable suppressed : current.getSuppressed()) {
                if (suppressed == expected) {
                    return suppressed;
                }
            }
        }
        return null;
    }

    private static void replaceOperatorLtm(
            ActionExecutionOperator<?, ?> operator, Mem0LongTermMemory ltm) throws Exception {
        Field ltmField = ActionExecutionOperator.class.getDeclaredField("ltm");
        ltmField.setAccessible(true);
        ltmField.set(operator, ltm);
    }

    private static void replaceOperatorField(
            ActionExecutionOperator<?, ?> operator, String name, Object value) throws Exception {
        Field field = ActionExecutionOperator.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(operator, value);
    }

    /**
     * Swaps the state handler {@link AbstractStreamOperator} inherits, returning the previous one.
     *
     * <p>{@code super.close()} compiles to {@code stateHandler.dispose()} and binds statically, so
     * a subclass cannot intercept the call. Replacing the inherited handler is what makes the super
     * call observable, and what lets it be made to fail.
     */
    private static StreamOperatorStateHandler replaceStateHandler(
            ActionExecutionOperator<?, ?> operator, StreamOperatorStateHandler handler)
            throws Exception {
        Field field = AbstractStreamOperator.class.getDeclaredField("stateHandler");
        field.setAccessible(true);
        StreamOperatorStateHandler previous = (StreamOperatorStateHandler) field.get(operator);
        field.set(operator, handler);
        return previous;
    }

    private static KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> openCloseTestHarness()
            throws Exception {
        KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class));
        testHarness.open();
        return testHarness;
    }

    @Test
    void closeInterruptsOutstandingPythonCallBeforeJoiningActionWorkers() throws Exception {
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness = openCloseTestHarness();
        ActionExecutionOperator<?, ?> operator =
                (ActionExecutionOperator<?, ?>) harness.getOperator();
        CloseComponents components = new CloseComponents();
        components.installInto(operator);
        StreamOperatorStateHandler originalHandler =
                replaceStateHandler(operator, mock(StreamOperatorStateHandler.class));
        CountDownLatch releaseCallback = new CountDownLatch(1);
        CountDownLatch callbackStarted = new CountDownLatch(1);
        CountDownLatch callbackExited = new CountDownLatch(1);
        AtomicBoolean callbackInterrupted = new AtomicBoolean();
        AtomicInteger closedWorkerInterpreters = new AtomicInteger();
        AtomicReference<Throwable> actionFailure = new AtomicReference<>();
        BlockingQueue<ThrowingRunnable<? extends Exception>> mailbox = new LinkedBlockingQueue<>();
        ExecutorService closingThread = Executors.newSingleThreadExecutor();
        PythonInterpreterManager interpreters =
                new PythonInterpreterManager(
                        mockInterpreter(),
                        () -> {
                            PythonInterpreter interpreter = mockInterpreter();
                            doAnswer(
                                            invocation -> {
                                                closedWorkerInterpreters.incrementAndGet();
                                                return null;
                                            })
                                    .when(interpreter)
                                    .close();
                            return interpreter;
                        },
                        1);
        ParallelExecutionLock lock = new ParallelExecutionLock();
        ContinuationActionExecutor batch =
                new ContinuationActionExecutor(
                        1,
                        interpreters::releaseCurrentThreadInterpreter,
                        lock,
                        new ParallelExecutionContextLifecycle() {
                            @Override
                            public void suspend(Object key, ActionTask task) {}

                            @Override
                            public void resume(Object key, ActionTask task) {}
                        });
        Callable<String> pythonCall =
                () ->
                        interpreters.withInterpreter(
                                interpreter -> {
                                    callbackStarted.countDown();
                                    try {
                                        releaseCallback.await();
                                    } catch (InterruptedException e) {
                                        callbackInterrupted.set(true);
                                    } finally {
                                        callbackExited.countDown();
                                    }
                                    return "late";
                                });
        ParallelExecutionTask work =
                new ParallelExecutionTask() {
                    @Override
                    public void setup(Object key, long recordIndex, long taskIndex) {}

                    @Override
                    public void execute() {
                        try {
                            // The callback retains the interpreter lifecycle read lock after
                            // the action stops waiting. Action-worker exit needs its write lock.
                            interpreters.withInterpreter(interpreter -> null);
                            ContinuationContext context = new ContinuationContext();
                            CompletableFuture<String> callback =
                                    batch.submitAsync(context, pythonCall);
                            // Time out only the wait, leaving outstanding work for shutdown.
                            CompletableFuture<String> wait =
                                    callback.thenApply(value -> value)
                                            .orTimeout(1, TimeUnit.SECONDS);
                            assertThatThrownBy(() -> batch.awaitFuture(context, wait))
                                    .hasCauseInstanceOf(
                                            java.util.concurrent.TimeoutException.class);
                        } catch (Throwable t) {
                            actionFailure.set(t);
                        }
                    }

                    @Override
                    public boolean isDone() {
                        return true;
                    }

                    @Override
                    public void commit() {}

                    @Override
                    public void finishGroup(ParallelExecutionTask lastCommitted) {}
                };
        ParallelExecutionCoordinator coordinator =
                new ParallelExecutionCoordinator(
                        lock,
                        (mail, description) -> mailbox.add(mail),
                        () -> work,
                        interpreters::releaseCurrentThreadInterpreter,
                        1,
                        60000);
        ActionTaskContextManager contexts =
                new ActionTaskContextManager(
                        operator,
                        components.durableExecManager,
                        1,
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        Field executorField =
                ActionTaskContextManager.class.getDeclaredField("continuationActionExecutor");
        executorField.setAccessible(true);
        executorField.set(contexts, batch);
        RunnerContextImpl runner = mock(RunnerContextImpl.class);
        Field runnerField = ActionTaskContextManager.class.getDeclaredField("runnerContext");
        runnerField.setAccessible(true);
        runnerField.set(contexts, runner);
        doAnswer(
                        invocation -> {
                            assertThat(callbackExited.getCount()).isZero();
                            assertThat(closedWorkerInterpreters.get()).isEqualTo(2);
                            return null;
                        })
                .when(runner)
                .close();
        replaceOperatorField(operator, "executionCoordinator", coordinator);
        replaceOperatorField(operator, "contextManager", contexts);
        try {
            lock.acquireByMain();
            coordinator.addTask("key");
            lock.release();
            assertThat(callbackStarted.await(5, TimeUnit.SECONDS)).isTrue();
            ThrowingRunnable<? extends Exception> completed = mailbox.poll(5, TimeUnit.SECONDS);
            assertThat(completed).isNotNull();
            completed.run();
            assertThat(actionFailure.get()).isNull();
            assertThat(callbackExited.getCount()).isEqualTo(1);
            Future<?> closing =
                    closingThread.submit(
                            () -> {
                                operator.close();
                                return null;
                            });
            // With sequential shutdown this hangs joining Action-worker cleanup, so the batch
            // worker never receives the interrupt that would release its lifecycle read lock.
            closing.get(5, TimeUnit.SECONDS);
            assertThat(callbackInterrupted).isTrue();
            assertThat(closedWorkerInterpreters.get()).isEqualTo(2);
        } finally {
            // Also release a broken implementation so a failed regression cannot leak threads.
            releaseCallback.countDown();
            closingThread.shutdown();
            assertThat(closingThread.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            coordinator.close();
            batch.close();
            interpreters.close();
            replaceOperatorField(operator, "executionCoordinator", null);
            components.detachFrom(operator);
            replaceStateHandler(operator, originalHandler);
            harness.close();
        }
    }

    /** The operator's components, stubbed so shutdown and close are observable. */
    private static final class CloseComponents {
        private final ParallelExecutionCoordinator coordinator =
                mock(ParallelExecutionCoordinator.class);
        private final ResourceCache resourceCache = mock(ResourceCache.class);
        private final ActionTaskContextManager contextManager =
                mock(ActionTaskContextManager.class);
        private final PythonBridgeManager pythonBridge = mock(PythonBridgeManager.class);
        private final TraceLogWriter traceLogWriter = mock(TraceLogWriter.class);
        private final DurableExecutionManager durableExecManager =
                mock(DurableExecutionManager.class);

        private void installInto(ActionExecutionOperator<?, ?> operator) throws Exception {
            replaceOperatorField(operator, "executionCoordinator", coordinator);
            replaceOperatorField(operator, "resourceCache", resourceCache);
            replaceOperatorField(operator, "contextManager", contextManager);
            replaceOperatorField(operator, "pythonBridge", pythonBridge);
            replaceOperatorField(operator, "traceLogWriter", traceLogWriter);
            replaceOperatorField(operator, "durableExecManager", durableExecManager);
        }

        /** Detaches the mocks so the harness teardown does not re-trigger the failure. */
        private void detachFrom(ActionExecutionOperator<?, ?> operator) throws Exception {
            replaceOperatorField(operator, "executionCoordinator", null);
            replaceOperatorField(operator, "resourceCache", null);
            replaceOperatorField(operator, "contextManager", null);
            replaceOperatorField(operator, "pythonBridge", null);
            replaceOperatorField(operator, "traceLogWriter", null);
            replaceOperatorField(operator, "durableExecManager", null);
        }

        /**
         * Verifies every component was released, in the documented order, with {@code
         * super.close()} last.
         *
         * <p>Order is load-bearing rather than incidental: {@code resourceCache} must close before
         * {@code pythonBridge} because cached resources may hold Python references, and {@code
         * super.close()} disposes the state backends the components run against.
         */
        private void verifyClosedInOrder(StreamOperatorStateHandler stateHandler) throws Exception {
            InOrder inOrder =
                    inOrder(
                            coordinator,
                            resourceCache,
                            contextManager,
                            pythonBridge,
                            traceLogWriter,
                            durableExecManager,
                            stateHandler);
            inOrder.verify(coordinator).shutdown();
            inOrder.verify(contextManager).shutdownAsyncExecutor();
            inOrder.verify(coordinator).close();
            inOrder.verify(contextManager).close();
            inOrder.verify(resourceCache).close();
            inOrder.verify(pythonBridge).close();
            inOrder.verify(traceLogWriter).close();
            inOrder.verify(durableExecManager).close();
            inOrder.verify(stateHandler).dispose();
        }
    }

    @Test
    void shutdownFailureDoesNotSkipTheOtherPoolOrResourceCleanup() throws Exception {
        KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness = openCloseTestHarness();
        ActionExecutionOperator<?, ?> operator =
                (ActionExecutionOperator<?, ?>) harness.getOperator();
        CloseComponents components = new CloseComponents();
        components.installInto(operator);
        StreamOperatorStateHandler stateHandler = mock(StreamOperatorStateHandler.class);
        StreamOperatorStateHandler originalHandler = replaceStateHandler(operator, stateHandler);
        doThrow(new IllegalStateException("action shutdown failed"))
                .when(components.coordinator)
                .shutdown();
        doThrow(new IllegalStateException("batch shutdown failed"))
                .when(components.contextManager)
                .shutdownAsyncExecutor();
        try {
            assertThatThrownBy(operator::close)
                    .hasMessage("action shutdown failed")
                    .satisfies(
                            failure ->
                                    assertThat(failure.getSuppressed())
                                            .extracting(Throwable::getMessage)
                                            .containsExactly("batch shutdown failed"));
            components.verifyClosedInOrder(stateHandler);
        } finally {
            components.detachFrom(operator);
            replaceStateHandler(operator, originalHandler);
            harness.close();
        }
    }

    /**
     * A failing component must not strand the ones behind it. This matters most for {@code
     * resourceCache}, which aggregates its own failures, and for {@code pythonBridge}, which
     * releases the embedded Python interpreter.
     *
     * <p>Also pins that {@code super.close()} still runs. {@link AbstractStreamOperator#close()}
     * disposes the state handler, so skipping it strands the state backends.
     */
    @Test
    void closeClosesEveryComponentWhenAnEarlierCloseFails() throws Exception {
        KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                openCloseTestHarness();
        ActionExecutionOperator<Long, Object> operator =
                (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

        CloseComponents components = new CloseComponents();
        doThrow(new IllegalStateException("resource cache close failed"))
                .when(components.resourceCache)
                .close();
        components.installInto(operator);
        StreamOperatorStateHandler stateHandler = mock(StreamOperatorStateHandler.class);
        StreamOperatorStateHandler realStateHandler = replaceStateHandler(operator, stateHandler);

        try {
            assertThatThrownBy(operator::close)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("resource cache close failed")
                    // Contract 3: with super.close() healthy, nothing is attached to the failure.
                    .satisfies(thrown -> assertThat(thrown.getSuppressed()).isEmpty());

            components.verifyClosedInOrder(stateHandler);
        } finally {
            components.detachFrom(operator);
            replaceStateHandler(operator, realStateHandler);
            testHarness.close();
        }
    }

    /**
     * A {@code super.close()} failure must aggregate with the component failures rather than
     * replace them: the earlier component failure still reaches the caller, with the super failure
     * attached to it as suppressed.
     */
    @Test
    void closeAggregatesSuperCloseFailureWithComponentFailure() throws Exception {
        KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                openCloseTestHarness();
        ActionExecutionOperator<Long, Object> operator =
                (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

        CloseComponents components = new CloseComponents();
        doThrow(new IllegalStateException("resource cache close failed"))
                .when(components.resourceCache)
                .close();
        components.installInto(operator);
        StreamOperatorStateHandler stateHandler = mock(StreamOperatorStateHandler.class);
        doThrow(new IllegalStateException("state handler dispose failed"))
                .when(stateHandler)
                .dispose();
        StreamOperatorStateHandler realStateHandler = replaceStateHandler(operator, stateHandler);

        try {
            assertThatThrownBy(operator::close)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("resource cache close failed")
                    .satisfies(
                            thrown ->
                                    assertThat(thrown.getSuppressed())
                                            .extracting(Throwable::getMessage)
                                            .containsExactly("state handler dispose failed"));

            components.verifyClosedInOrder(stateHandler);
        } finally {
            components.detachFrom(operator);
            replaceStateHandler(operator, realStateHandler);
            testHarness.close();
        }
    }

    /** Java-side stand-in for the Python-backed LTM wrapper used to observe the failure path. */
    private static final class RecordingMem0LongTermMemory extends Mem0LongTermMemory {
        private final List<String> recordedKeys = new ArrayList<>();
        private final List<String> pendingObservationKeys = new ArrayList<>();
        private final List<String> pendingObservationIds = new ArrayList<>();
        private final List<String> drainedObservationKeys = new ArrayList<>();
        private String currentKey;
        private String currentObservationId;
        private boolean updateObservationConfigured = true;
        private boolean observationSuppressed;
        private int drainCallCount;
        private RuntimeException drainFailure;

        private RecordingMem0LongTermMemory() {
            super(null, null, () -> {});
        }

        @Override
        public void configureObservation(
                boolean updateObservationEnabled,
                boolean getObservationEnabled,
                boolean searchObservationEnabled) {
            updateObservationConfigured = updateObservationEnabled;
        }

        @Override
        public void switchContext(
                String partitionKey, String observationId, boolean observationSuppressed) {
            currentKey = partitionKey;
            currentObservationId = observationId;
            this.observationSuppressed = observationSuppressed;
        }

        @Override
        public MemorySet getMemorySet(String name) {
            MemorySet memorySet = new MemorySet(name);
            memorySet.setLtm(this);
            return memorySet;
        }

        @Override
        public List<String> add(
                MemorySet memorySet,
                List<String> memoryItems,
                @javax.annotation.Nullable List<Map<String, Object>> metadatas) {
            recordedKeys.add(currentKey);
            if (!updateObservationConfigured || observationSuppressed) {
                return List.of("memory-id");
            }
            pendingObservationKeys.add(currentKey);
            pendingObservationIds.add(currentObservationId);
            return List.of("memory-id");
        }

        @Override
        public String drainObservationRecordsJson(String partitionKey, String observationId) {
            drainCallCount++;
            if (drainFailure != null) {
                throw drainFailure;
            }
            for (int index = pendingObservationKeys.size() - 1; index >= 0; index--) {
                if (pendingObservationKeys.get(index).equals(partitionKey)
                        && pendingObservationIds.get(index).equals(observationId)) {
                    drainedObservationKeys.add(pendingObservationKeys.remove(index));
                    pendingObservationIds.remove(index);
                }
            }
            return "[]";
        }

        @Override
        public void close() {}

        private List<String> recordedKeys() {
            return recordedKeys;
        }

        private int drainCallCount() {
            return drainCallCount;
        }

        private List<String> pendingObservationKeys() {
            return pendingObservationKeys;
        }

        private List<String> drainedObservationKeys() {
            return drainedObservationKeys;
        }

        private void failDrainWith(RuntimeException failure) {
            drainFailure = failure;
        }
    }

    @Test
    void testInMemoryActionStateStoreIntegration() throws Exception {
        AgentPlan agentPlanWithStateStore = TestAgent.getAgentPlan(false);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                agentPlanWithStateStore, true, new InMemoryActionStateStore(false)),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            InMemoryActionStateStore actionStateStore =
                    (InMemoryActionStateStore)
                            operator.getDurableExecutionManager().getActionStateStore();

            assertThat(actionStateStore).isNotNull();
            assertThat(actionStateStore.getKeyedActionStates()).isEmpty();

            // Process an element and verify action state is created and managed
            testHarness.processElement(new StreamRecord<>(5L));
            operator.waitInFlightEventsFinished();

            // Verify that action states were created during processing
            Map<Object, Map<String, ActionState>> actionStates =
                    actionStateStore.getKeyedActionStates();
            assertThat(actionStates).isNotEmpty();

            // Verify the content of stored action states
            assertThat(actionStates.size()).isEqualTo(1);

            // Verify each action state contains expected information
            for (Map.Entry<Object, Map<String, ActionState>> outerEntry : actionStates.entrySet()) {
                for (Map.Entry<String, ActionState> entry : outerEntry.getValue().entrySet()) {
                    ActionState state = entry.getValue();
                    assertThat(state).isNotNull();
                    assertThat(state.getTaskEvent()).isNotNull();

                    // Check that output events were captured
                    assertThat(state.getOutputEvents()).isNotEmpty();
                }
            }

            // Verify output
            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(12L);

            // Test checkpoint complete triggers cleanup
            testHarness.notifyOfCompletedCheckpoint(1L);
        }
    }

    /** A EventListener for unit test */
    public static class TestEventListener implements EventListener {
        public boolean called = false;
        public final List<String> eventTypes = new ArrayList<>();

        @Override
        public void onEventProcessed(EventContext context, Event event) {
            this.called = true;
            this.eventTypes.add(event.getType());
        }
    }

    /** Fails while processing an Action's output Event. */
    public static class FailingMiddleEventListener implements EventListener {
        @Override
        public void onEventProcessed(EventContext context, Event event) {
            if (TestAgent.MiddleEvent.EVENT_TYPE.equals(event.getType())) {
                throw new IllegalStateException("Failed to process Action output Event");
            }
        }
    }

    /** Records TraceRecord instances appended by the operator. */
    public static class RecordingTraceLogger implements TraceLogger {
        private static final List<TraceRecord> RECORDS = new ArrayList<>();
        private static int createdCount;
        private static int openCount;
        private static int flushCount;
        private static int closeCount;

        public RecordingTraceLogger() {
            createdCount++;
        }

        static void reset() {
            RECORDS.clear();
            createdCount = 0;
            openCount = 0;
            flushCount = 0;
            closeCount = 0;
        }

        static List<TraceRecord> records() {
            return List.copyOf(RECORDS);
        }

        static int createdCount() {
            return createdCount;
        }

        static int openCount() {
            return openCount;
        }

        static int flushCount() {
            return flushCount;
        }

        static int closeCount() {
            return closeCount;
        }

        @Override
        public void open(TraceLoggerOpenParams params) {
            openCount++;
        }

        @Override
        public void append(TraceRecord record, TraceLogLevel level) {
            RECORDS.add(record);
        }

        @Override
        public void flush() {
            flushCount++;
        }

        @Override
        public void close() {
            closeCount++;
        }
    }

    private static TraceRecord findExecutionRecord(String entityName, String status) {
        return RecordingTraceLogger.records().stream()
                .filter(
                        record ->
                                !TraceContext.EVENT_ENTITY_TYPE.equals(
                                        record.getContext().getEntityType()))
                .filter(record -> entityName.equals(record.getContext().getEntityName()))
                .filter(record -> status.equals(record.getStatus()))
                .findFirst()
                .orElseThrow(
                        () ->
                                new AssertionError(
                                        "Missing TraceRecord: " + entityName + "/" + status));
    }

    private static TraceRecord findEventRecord(String eventType) {
        return RecordingTraceLogger.records().stream()
                .filter(
                        record ->
                                TraceContext.EVENT_ENTITY_TYPE.equals(
                                        record.getContext().getEntityType()))
                .filter(record -> eventType.equals(record.getContext().getEntityName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing TraceRecord: " + eventType));
    }

    private static AgentConfiguration traceEnabledConfig() {
        AgentConfiguration config = new AgentConfiguration();
        config.set(TraceLogOptions.TARGETS, List.of(TraceLogTarget.all()));
        return config;
    }

    @Test
    void testEventListenersFromAgentConfig() throws Exception {
        final AgentConfiguration config = traceEnabledConfig();
        config.set(
                AgentExecutionOptions.EVENT_LISTENERS, List.of(TestEventListener.class.getName()));
        final AgentPlan agentPlan = TestAgent.getAgentPlanWithConfig(config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            final ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            final Field eventListenersField = EventRouter.class.getDeclaredField("eventListeners");
            eventListenersField.setAccessible(true);
            final Object obj = eventListenersField.get(operator.getEventRouter());
            assertThat(obj).isNotNull();
            assertThat(obj).isInstanceOf(List.class);

            final List eventListeners = (List) obj;
            assertThat(eventListeners.size()).isEqualTo(1);

            final Object listener = eventListeners.get(0);
            assertThat(listener).isInstanceOf(TestEventListener.class);

            // listener should not have been triggered yet
            boolean called = ((TestEventListener) listener).called;
            assertThat(called).isFalse();

            // process a some element to trigger the operator logic
            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();

            // listener should have been invoked after element processing
            TestEventListener testEventListener = (TestEventListener) listener;
            called = testEventListener.called;
            assertThat(called).isTrue();
            assertThat(testEventListener.eventTypes)
                    .contains(
                            InputEvent.EVENT_TYPE,
                            TestAgent.MiddleEvent.EVENT_TYPE,
                            OutputEvent.EVENT_TYPE)
                    .allMatch(type -> !type.startsWith("_execution_"));
            assertThat(RecordingTraceLogger.records())
                    .anyMatch(record -> TraceRecord.Statuses.STARTED.equals(record.getStatus()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testActionExecutionRecordsCarryContext(boolean parallelExecution) throws Exception {
        if (parallelExecution) {
            assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        }
        final AgentConfiguration config = traceEnabledConfig();
        config.set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallelExecution);
        config.set(AgentExecutionOptions.AGENT_RUN_BEGIN_EVENT, true);
        final AgentPlan agentPlan = TestAgent.getAgentPlanWithConfig(config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();
        }

        TraceRecord runStarted =
                RecordingTraceLogger.records().stream()
                        .filter(
                                r ->
                                        "agent_run".equals(r.getContext().getEntityType())
                                                && TraceRecord.Statuses.STARTED.equals(
                                                        r.getStatus()))
                        .findFirst()
                        .orElseThrow();
        TraceRecord action1Started = findExecutionRecord("action1", TraceRecord.Statuses.STARTED);
        TraceRecord action1Finished = findExecutionRecord("action1", TraceRecord.Statuses.SUCCESS);
        TraceRecord action2Started = findExecutionRecord("action2", TraceRecord.Statuses.STARTED);
        TraceRecord action2Finished = findExecutionRecord("action2", TraceRecord.Statuses.SUCCESS);

        assertThat(action1Started.getContext().getInputRunId()).isNotBlank();
        assertThat(action1Started.getContext().getBusinessKey()).isEqualTo("1");
        assertThat(action1Started.getContext().getEntityType()).isEqualTo("action");
        assertThat(action1Started.getContext().getParentExecutionId())
                .isEqualTo(runStarted.getContext().getExecutionId());
        assertThat(action1Started.getStatus()).isEqualTo(TraceRecord.Statuses.STARTED);
        assertThat(action1Finished.getContext().getExecutionId())
                .isEqualTo(action1Started.getContext().getExecutionId());
        assertThat(action1Finished.getStatus()).isEqualTo(TraceRecord.Statuses.SUCCESS);
        assertThat(action1Started.getDurationMs()).isNull();
        assertThat(action1Finished.getDurationMs()).isPositive();

        assertThat(action2Started.getContext().getInputRunId())
                .isEqualTo(action1Started.getContext().getInputRunId());
        assertThat(action2Started.getContext().getParentExecutionId())
                .isEqualTo(runStarted.getContext().getExecutionId());
        assertThat(action2Finished.getContext().getExecutionId())
                .isEqualTo(action2Started.getContext().getExecutionId());

        TraceRecord inputEvent = findEventRecord(InputEvent.EVENT_TYPE);
        TraceRecord runBeginEvent = findEventRecord(AgentRunBeginEvent.EVENT_TYPE);
        TraceRecord middleEvent = findEventRecord(TestAgent.MiddleEvent.EVENT_TYPE);
        assertThat(inputEvent.getContext().getInputRunId())
                .isEqualTo(action1Started.getContext().getInputRunId());
        assertThat(inputEvent.getContext().getEntityMetadata())
                .doesNotContainKeys("producerExecutionId", "upstreamEventId", "upstreamActionName");
        assertThat(runBeginEvent.getContext().getInputRunId())
                .isEqualTo(inputEvent.getContext().getInputRunId());
        assertThat(runBeginEvent.getContext().getBusinessKey())
                .isEqualTo(inputEvent.getContext().getBusinessKey());
        assertThat(runBeginEvent.getContext().getExecutionId()).isNull();
        assertThat(runBeginEvent.getContext().getEntityMetadata())
                .containsEntry(
                        "upstreamEventId",
                        inputEvent.getContext().getEntityMetadata().get("eventId"))
                .containsEntry("upstreamActionName", "agent_run_begin_action")
                .doesNotContainKey("producerExecutionId");
        assertThat(action1Started.getContext().getEntityMetadata().get("triggerEventId"))
                .isEqualTo(inputEvent.getContext().getEntityMetadata().get("eventId"));
        assertThat(action2Started.getContext().getEntityMetadata().get("triggerEventId"))
                .isEqualTo(middleEvent.getContext().getEntityMetadata().get("eventId"));
        assertThat(middleEvent.getContext().getInputRunId())
                .isEqualTo(action1Started.getContext().getInputRunId());
        assertThat(middleEvent.getContext().getExecutionId()).isNull();
        assertThat(middleEvent.getContext().getEntityMetadata())
                .containsEntry("producerExecutionId", action1Started.getContext().getExecutionId())
                .containsEntry(
                        "upstreamEventId",
                        inputEvent.getContext().getEntityMetadata().get("eventId"))
                .containsEntry("upstreamActionName", "action1");
        assertThat(middleEvent.getContext().getEntityName())
                .isEqualTo(TestAgent.MiddleEvent.EVENT_TYPE);
        assertThat(middleEvent.getContext().getEntityType())
                .isEqualTo(TraceContext.EVENT_ENTITY_TYPE);

        TraceRecord outputEvent = findEventRecord(OutputEvent.EVENT_TYPE);
        assertThat(outputEvent.getContext().getInputRunId())
                .isEqualTo(inputEvent.getContext().getInputRunId());
        assertThat(outputEvent.getContext().getExecutionId()).isNull();
        assertThat(outputEvent.getContext().getEntityMetadata())
                .containsEntry("producerExecutionId", action2Started.getContext().getExecutionId())
                .containsEntry(
                        "upstreamEventId",
                        middleEvent.getContext().getEntityMetadata().get("eventId"))
                .containsEntry("upstreamActionName", "action2");
        assertThat(outputEvent.getContext().getEntityName()).isEqualTo(OutputEvent.EVENT_TYPE);
        assertThat(outputEvent.getContext().getEntityType())
                .isEqualTo(TraceContext.EVENT_ENTITY_TYPE);
    }

    @Test
    @Timeout(10)
    void actionCannotSendInputEvent() throws Exception {
        Action action =
                new Action(
                        "emitChildInputOnce",
                        new JavaFunction(
                                TestAgent.class,
                                "emitChildInputOnce",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        List.of(InputEvent.EVENT_TYPE));
        AgentPlan agentPlan = new AgentPlan(Map.of(action.getName(), action), new HashMap<>());

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> harness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            harness.open();
            harness.processElement(new StreamRecord<>(1L));
            assertThatThrownBy(
                            () ->
                                    ((ActionExecutionOperator<?, ?>) harness.getOperator())
                                            .waitInFlightEventsFinished())
                    .rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith(
                            "Action 'emitChildInputOnce' cannot send an InputEvent.");
        }
    }

    @Test
    void testActionFailureRecordCarriesProblemCategory() throws Exception {
        final AgentConfiguration config = traceEnabledConfig();
        AgentPlan basePlan = TestAgent.getDurableExceptionUncaughtAgentPlan();
        AgentPlan agentPlan =
                new AgentPlan(
                        basePlan.getActions(),
                        basePlan.getResourceProviders(),
                        config,
                        basePlan.getAgentName());

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));
            assertThatThrownBy(operator::waitInFlightEventsFinished)
                    .hasCauseInstanceOf(ActionExecutionOperator.ActionTaskExecutionException.class);
        }

        TraceRecord failed =
                findExecutionRecord("durableExceptionUncaughtAction", TraceRecord.Statuses.FAILED);
        assertThat(failed.getProblemCategory())
                .isEqualTo(ExecutionReporter.ProblemCategories.ACTION_EXECUTION_FAILED);
        assertThat(failed.getAttributes().get("errorType"))
                .isEqualTo(IllegalStateException.class.getName());
        assertThat(String.valueOf(failed.getAttributes().get("errorMessage")))
                .contains("Simulated LLM failure");
    }

    @Test
    void testActionFinishesBeforeItsOutputEventIsProcessed() throws Exception {
        AgentConfiguration config = traceEnabledConfig();
        config.set(
                AgentExecutionOptions.EVENT_LISTENERS,
                List.of(FailingMiddleEventListener.class.getName()));
        AgentPlan agentPlan = TestAgent.getAgentPlanWithConfig(config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));
            assertThatThrownBy(operator::waitInFlightEventsFinished)
                    .hasCauseInstanceOf(ActionExecutionOperator.ActionTaskExecutionException.class)
                    .rootCause()
                    .hasMessage("Failed to process Action output Event");
        }

        TraceRecord started = findExecutionRecord("action1", TraceRecord.Statuses.STARTED);
        TraceRecord finished = findExecutionRecord("action1", TraceRecord.Statuses.SUCCESS);
        assertThat(finished.getContext().getExecutionId())
                .isEqualTo(started.getContext().getExecutionId());
        assertThat(RecordingTraceLogger.records())
                .noneMatch(
                        record ->
                                TraceRecord.Statuses.FAILED.equals(record.getStatus())
                                        && "action1".equals(record.getContext().getEntityName()));
    }

    @Test
    void testActionContinuationEmitsStartedRecordOnce() throws Exception {
        final AgentConfiguration config = traceEnabledConfig();
        AgentPlan basePlan = TestAgent.getAsyncAgentPlan(false);
        AgentPlan agentPlan =
                new AgentPlan(
                        basePlan.getActions(),
                        basePlan.getResourceProviders(),
                        config,
                        basePlan.getAgentName());

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(5L));
            operator.waitInFlightEventsFinished();
        }

        assertThat(RecordingTraceLogger.records())
                .filteredOn(
                        record ->
                                TraceRecord.Statuses.STARTED.equals(record.getStatus())
                                        && "asyncAction1"
                                                .equals(record.getContext().getEntityName()))
                .hasSize(1);
        TraceRecord started = findExecutionRecord("asyncAction1", TraceRecord.Statuses.STARTED);
        TraceRecord finished = findExecutionRecord("asyncAction1", TraceRecord.Statuses.SUCCESS);
        assertThat(finished.getContext()).isEqualTo(started.getContext());
        assertThat(finished.getDurationMs()).isPositive();
    }

    @Test
    void testDoesNotPruneBeforeCheckpointComplete() throws Exception {
        AgentPlan agentPlanWithStateStore = TestAgent.getAgentPlan(false);
        RecordingActionStateStore actionStateStore = new RecordingActionStateStore();

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                agentPlanWithStateStore, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(5L));
            operator.waitInFlightEventsFinished();
            assertThat(actionStateStore.getPrunedSeqNums()).isEmpty();

            testHarness.snapshot(1L, 1L);
            assertThat(actionStateStore.getPrunedSeqNums()).isEmpty();
            testHarness.notifyOfCompletedCheckpoint(1L);

            assertThat(actionStateStore.getPrunedSeqNums()).containsExactly(0L);
        }
    }

    @Test
    void testDoesNotPruneSeqsInFlight() throws Exception {
        AgentPlan agentPlanWithStateStore = TestAgent.getAgentPlan(false);
        RecordingActionStateStore actionStateStore = new RecordingActionStateStore();

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                agentPlanWithStateStore, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(5L));
            operator.waitInFlightEventsFinished();
            actionStateStore.clearPruneCalls();

            testHarness.processElement(new StreamRecord<>(5L));
            // The second input is now in flight (a processing key) but not yet completed.
            assertThat(operator.getOperatorStateManager().getProcessingKeys()).containsExactly(5L);

            testHarness.snapshot(1L, 1L);
            testHarness.notifyOfCompletedCheckpoint(1L);

            assertThat(actionStateStore.getPrunedSeqNums()).containsExactly(0L);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testEventAndExecutionRecordsShareSingleLogger(boolean selectAction1Only) throws Exception {
        AgentConfiguration config =
                selectAction1Only ? new AgentConfiguration() : traceEnabledConfig();
        if (selectAction1Only) {
            config.set(
                    TraceLogOptions.TARGETS,
                    List.of(
                            TraceLogTarget.events(),
                            TraceLogTarget.action("action1", TraceLogLevel.VERBOSE)));
        }
        AgentPlan agentPlan = TestAgent.getAgentPlanWithConfig(config);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();

            assertThat(RecordingTraceLogger.createdCount()).isEqualTo(1);
            assertThat(RecordingTraceLogger.openCount()).isEqualTo(1);
            assertThat(RecordingTraceLogger.flushCount())
                    .isEqualTo(RecordingTraceLogger.records().size());
            assertThat(RecordingTraceLogger.records())
                    .anySatisfy(
                            record ->
                                    assertThat(record.getContext().getEntityName())
                                            .isEqualTo(InputEvent.EVENT_TYPE));
            assertThat(RecordingTraceLogger.records())
                    .anySatisfy(
                            record ->
                                    assertThat(record.getStatus())
                                            .isEqualTo(TraceRecord.Statuses.STARTED));
            if (selectAction1Only) {
                assertThat(
                                RecordingTraceLogger.records().stream()
                                        .filter(
                                                record ->
                                                        "action"
                                                                .equals(
                                                                        record.getContext()
                                                                                .getEntityType()))
                                        .map(record -> record.getContext().getEntityName()))
                        .containsOnly("action1");
            }

            Field metricGroupField = ActionExecutionOperator.class.getDeclaredField("metricGroup");
            metricGroupField.setAccessible(true);
            FlinkAgentsMetricGroupImpl metricGroup =
                    (FlinkAgentsMetricGroupImpl) metricGroupField.get(operator);
            assertThat(
                            metricGroup
                                    .getSubGroup("action", "action1")
                                    .getHistogram("actionExecutionLatencyMs")
                                    .getCount())
                    .isEqualTo(1L);
            assertThat(
                            metricGroup
                                    .getSubGroup("action", "action2")
                                    .getHistogram("actionExecutionLatencyMs")
                                    .getCount())
                    .isEqualTo(1L);
        }

        assertThat(RecordingTraceLogger.closeCount()).isEqualTo(1);
    }

    @Test
    void testTraceLogBaseDirFromAgentConfig() throws Exception {
        String baseLogDir = "/tmp/flink-agents-test";
        AgentConfiguration config = new AgentConfiguration();
        config.set(TraceLogOptions.OUTPUT_TYPE, LoggerType.FILE);
        config.set(TraceLogOptions.BASE_DIR, baseLogDir);
        config.set(TraceLogOptions.PRETTY_PRINT, true);
        AgentPlan agentPlan = TestAgent.getAgentPlanWithConfig(config);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(agentPlan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            Object traceLogger = operator.getEventRouter().getTraceLogger();
            assertThat(traceLogger).isInstanceOf(FileTraceLogger.class);

            Field configField = FileTraceLogger.class.getDeclaredField("config");
            configField.setAccessible(true);
            Object loggerConfig = configField.get(traceLogger);
            Field propertiesField = loggerConfig.getClass().getDeclaredField("properties");
            propertiesField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, Object> properties =
                    (Map<String, Object>) propertiesField.get(loggerConfig);
            @SuppressWarnings("unchecked")
            Map<String, Object> agentConfig =
                    (Map<String, Object>)
                            properties.get(TraceLoggerConfig.AGENT_CONFIG_PROPERTY_KEY);
            assertThat(agentConfig.get(TraceLogOptions.BASE_DIR.getKey())).isEqualTo(baseLogDir);
            assertThat(agentConfig.get(TraceLogOptions.PRETTY_PRINT.getKey())).isEqualTo(true);
        }
    }

    @Test
    void testActionStateStoreContentVerification() throws Exception {
        AgentPlan agentPlanWithStateStore = TestAgent.getAgentPlan(false);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                agentPlanWithStateStore, true, new InMemoryActionStateStore(false)),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            InMemoryActionStateStore actionStateStore =
                    (InMemoryActionStateStore)
                            operator.getDurableExecutionManager().getActionStateStore();

            Long inputValue = 3L;
            testHarness.processElement(new StreamRecord<>(inputValue));
            operator.waitInFlightEventsFinished();

            Map<Object, Map<String, ActionState>> actionStates =
                    actionStateStore.getKeyedActionStates();
            assertThat(actionStates).hasSize(1);

            // Verify specific action states by examining the keys
            for (Map.Entry<Object, Map<String, ActionState>> outerEntry : actionStates.entrySet()) {
                for (Map.Entry<String, ActionState> entry : outerEntry.getValue().entrySet()) {
                    String stateKey = entry.getKey();
                    ActionState state = entry.getValue();

                    // Verify the state key is current-format and belongs to the typed input key.
                    assertThat(ActionStateUtil.parseKey(stateKey)).hasSize(5);
                    assertThat(ActionStateUtil.parseKeyGroup(stateKey))
                            .isEqualTo(KeyGroupRangeAssignment.assignToKeyGroup(inputValue, 128));

                    // Verify task event is properly stored
                    Event taskEvent = state.getTaskEvent();
                    assertThat(taskEvent).isNotNull();

                    // Verify memory updates contain expected data
                    if (!state.getShortTermMemoryUpdates().isEmpty()) {
                        // For action1, memory should contain input + 1
                        assertThat(state.getShortTermMemoryUpdates().get(0).getPath())
                                .isEqualTo("tmp");
                        assertThat(state.getShortTermMemoryUpdates().get(0).getValue())
                                .isEqualTo(inputValue + 1);
                    }

                    // Verify output events are captured
                    assertThat(state.getOutputEvents()).isNotEmpty();

                    // Check the type of events in the output
                    Event outputEvent = state.getOutputEvents().get(0);
                    assertThat(outputEvent).isNotNull();
                    if (outputEvent instanceof TestAgent.MiddleEvent) {
                        TestAgent.MiddleEvent middleEvent = (TestAgent.MiddleEvent) outputEvent;
                        assertThat(middleEvent.getNum()).isEqualTo(inputValue + 1);
                    } else if (outputEvent instanceof OutputEvent) {
                        OutputEvent finalOutput = (OutputEvent) outputEvent;
                        assertThat(finalOutput.getOutput()).isEqualTo((inputValue + 1) * 2);
                    }
                }
            }

            // Verify final output
            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo((inputValue + 1) * 2);
        }
    }

    @Test
    void testCompletedActionStateOmitsEventSources() throws Exception {
        AgentPlan agentPlan = TestAgent.getAgentPlan(false);
        SerializingActionStateStore actionStateStore = new SerializingActionStateStore();

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(3L));
            operator.waitInFlightEventsFinished();
        }

        assertThat(actionStateStore.getCompletedStateBytes()).hasSize(2);
        for (byte[] stateBytes : actionStateStore.getCompletedStateBytes().values()) {
            JsonNode state = OBJECT_MAPPER.readTree(stateBytes);
            for (JsonNode event :
                    List.of(state.path("taskEvent"), state.path("outputEvents").get(0))) {
                assertThat(event.has("upstreamEventId")).isFalse();
                assertThat(event.has("upstreamActionName")).isFalse();
            }
        }
    }

    @Test
    void testActionStateStoreStateManagement() throws Exception {
        AgentPlan agentPlanWithStateStore = TestAgent.getAgentPlan(false);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                agentPlanWithStateStore, true, new InMemoryActionStateStore(false)),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            InMemoryActionStateStore actionStateStore =
                    (InMemoryActionStateStore)
                            operator.getDurableExecutionManager().getActionStateStore();

            // Process multiple elements with same key to test state persistence
            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();

            // Verify initial state creation
            Map<Object, Map<String, ActionState>> actionStates =
                    actionStateStore.getKeyedActionStates();
            assertThat(actionStates).isNotEmpty();
            int initialStateCount = actionStates.size();

            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();

            // Verify state persists and grows for same key processing
            actionStates = actionStateStore.getKeyedActionStates();
            assertThat(actionStates.size()).isGreaterThanOrEqualTo(initialStateCount);

            // Process element with different key
            testHarness.processElement(new StreamRecord<>(2L));
            operator.waitInFlightEventsFinished();

            // Verify new states created for different key
            actionStates = actionStateStore.getKeyedActionStates();
            assertThat(actionStates.size()).isGreaterThan(initialStateCount);

            // Verify outputs
            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(3);
        }
    }

    @Test
    void testActionStateStoreCleanupAfterCheckpointComplete() throws Exception {
        AgentPlan agentPlanWithStateStore = TestAgent.getAgentPlan(false);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                agentPlanWithStateStore, true, new InMemoryActionStateStore(true)),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Process multiple elements with same key to test state persistence
            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();

            testHarness.processElement(new StreamRecord<>(2L));
            operator.waitInFlightEventsFinished();

            // Process element with different key
            testHarness.processElement(new StreamRecord<>(3L));
            operator.waitInFlightEventsFinished();

            // Verify outputs
            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(3);

            InMemoryActionStateStore actionStateStore =
                    (InMemoryActionStateStore)
                            operator.getDurableExecutionManager().getActionStateStore();
            assertThat(actionStateStore.getKeyedActionStates()).isNotEmpty();

            testHarness.snapshot(1L, 1L);
            testHarness.notifyOfCompletedCheckpoint(1L);

            assertThat(actionStateStore.getKeyedActionStates()).isEmpty();
        }
    }

    @Test
    void testEarlierCheckpointReplayKeepsDurableState() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableSyncAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(true);
        OperatorSubtaskState snapshot;

        TestAgent.DURABLE_CALL_COUNTER.set(0);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Simulate failure recovery from a checkpoint taken before this input was processed.
            snapshot = testHarness.snapshot(1L, 1L);

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            assertThat(TestAgent.DURABLE_CALL_COUNTER.get()).isEqualTo(1);
            assertThat(actionStateStore.getKeyedActionStates()).isNotEmpty();
        }

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.initializeState(snapshot);
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Replay the same input after restoring from the earlier checkpoint.
            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput).hasSize(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(21L);
            assertThat(TestAgent.DURABLE_CALL_COUNTER.get())
                    .as("Durable supplier should not be re-executed during replay")
                    .isEqualTo(1);
        }
    }

    @Test
    void testReplaySkipsCompletedActions() throws Exception {
        AgentPlan agentPlan = TestAgent.getAgentPlan(false);
        long inputValue = 7L;
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);
        TestAgent.ACTION1_CALL_COUNTER.set(0);
        TestAgent.ACTION2_CALL_COUNTER.set(0);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(inputValue));
            operator.waitInFlightEventsFinished();

            assertThat(TestAgent.ACTION1_CALL_COUNTER.get()).isEqualTo(1);
            assertThat(TestAgent.ACTION2_CALL_COUNTER.get()).isEqualTo(1);
        }

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            List<ActionTask> reusedTasks = new ArrayList<>();
            operator.addTaskLifecycleListener(
                    new TaskLifecycleListener() {
                        @Override
                        public void onActionReused(ActionTask task) {
                            reusedTasks.add(task);
                        }
                    });

            testHarness.processElement(new StreamRecord<>(inputValue));
            operator.waitInFlightEventsFinished();

            // Both engines must release the task contexts before the operator closes.
            assertThat(reusedTasks)
                    .extracting(task -> task.getAction().getName())
                    .containsExactlyInAnyOrder("action1", "action2");
            Field field = ActionExecutionOperator.class.getDeclaredField("contextManager");
            field.setAccessible(true);
            ActionTaskContextManager contexts = (ActionTaskContextManager) field.get(operator);
            assertThat(reusedTasks).noneMatch(contexts::hasContexts);

            List<StreamRecord<Object>> outputRecords =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(outputRecords).hasSize(1);
            assertThat(outputRecords.get(0).getValue()).isEqualTo((inputValue + 1) * 2);
            assertThat(TestAgent.ACTION1_CALL_COUNTER.get())
                    .as("Completed action1 must not be re-executed during replay")
                    .isEqualTo(1);
            assertThat(TestAgent.ACTION2_CALL_COUNTER.get())
                    .as("Completed action2 must not be re-executed during replay")
                    .isEqualTo(1);
        }
    }

    @Test
    void testActionStateStoreReplayRecordsReusedExecutions() throws Exception {
        AgentConfiguration config = traceEnabledConfig();
        AgentPlan basePlan = TestAgent.getAgentPlan(false);
        AgentPlan agentPlanWithStateStore =
                new AgentPlan(
                        basePlan.getActions(),
                        basePlan.getResourceProviders(),
                        config,
                        basePlan.getAgentName());
        InMemoryActionStateStore actionStateStore;
        String originalInputRunId;
        String originalInputEventId;
        String originalMiddleEventId;
        String originalOutputEventId;

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                agentPlanWithStateStore, true, new InMemoryActionStateStore(false)),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();
            actionStateStore =
                    (InMemoryActionStateStore)
                            operator.getDurableExecutionManager().getActionStateStore();

            long inputValue = 7L;
            testHarness.processElement(new StreamRecord<>(inputValue));
            operator.waitInFlightEventsFinished();

            TraceRecord action1Started =
                    findExecutionRecord("action1", TraceRecord.Statuses.STARTED);
            originalInputRunId = action1Started.getContext().getInputRunId();
            originalInputEventId =
                    (String)
                            findEventRecord(InputEvent.EVENT_TYPE)
                                    .getContext()
                                    .getEntityMetadata()
                                    .get("eventId");
            originalMiddleEventId =
                    (String)
                            findEventRecord(TestAgent.MiddleEvent.EVENT_TYPE)
                                    .getContext()
                                    .getEntityMetadata()
                                    .get("eventId");
            originalOutputEventId =
                    (String)
                            findEventRecord(OutputEvent.EVENT_TYPE)
                                    .getContext()
                                    .getEntityMetadata()
                                    .get("eventId");
        }

        RecordingTraceLogger.reset();

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(
                                agentPlanWithStateStore, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            long inputValue = 7L;
            testHarness.processElement(new StreamRecord<>(inputValue));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> outputRecords =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(outputRecords).hasSize(1);
            assertThat(outputRecords.get(0).getValue()).isEqualTo((inputValue + 1) * 2);
            assertThat(actionStateStore.getKeyedActionStates().get(inputValue)).hasSize(2);

            List<TraceRecord> replayEvents = RecordingTraceLogger.records();
            assertThat(replayEvents)
                    .filteredOn(record -> TraceRecord.Statuses.REUSED.equals(record.getStatus()))
                    .extracting(record -> record.getContext().getEntityName())
                    .containsExactlyInAnyOrder("action1", "action2");
            assertThat(replayEvents)
                    .noneMatch(
                            record ->
                                    TraceRecord.Statuses.SUCCESS.equals(record.getStatus())
                                            && List.of("action1", "action2")
                                                    .contains(record.getContext().getEntityName()));

            TraceRecord action1Reused = findExecutionRecord("action1", TraceRecord.Statuses.REUSED);
            TraceRecord action2Reused = findExecutionRecord("action2", TraceRecord.Statuses.REUSED);
            assertThat(replayEvents)
                    .filteredOn(
                            r ->
                                    "agent_run".equals(r.getContext().getEntityType())
                                            && "success".equals(r.getStatus()))
                    .singleElement()
                    .satisfies(r -> assertThat(r.getDurationMs()).isPositive());
            assertThat(action1Reused.getDurationMs()).isNull();
            assertThat(action2Reused.getDurationMs()).isNull();
            TraceRecord replayedInputEvent = findEventRecord(InputEvent.EVENT_TYPE);
            TraceRecord replayedMiddleEvent = findEventRecord(TestAgent.MiddleEvent.EVENT_TYPE);
            TraceRecord replayedOutputEvent = findEventRecord(OutputEvent.EVENT_TYPE);

            Object replayedInputEventId =
                    replayedInputEvent.getContext().getEntityMetadata().get("eventId");
            assertThat(replayedInputEventId).isNotEqualTo(originalInputEventId);
            assertThat(action1Reused.getContext().getInputRunId()).isNotEqualTo(originalInputRunId);
            assertThat(action2Reused.getContext().getInputRunId())
                    .isEqualTo(action1Reused.getContext().getInputRunId());
            assertThat(replayedMiddleEvent.getContext().getEntityMetadata().get("eventId"))
                    .isEqualTo(originalMiddleEventId);
            assertThat(replayedMiddleEvent.getContext().getExecutionId()).isNull();
            assertThat(replayedMiddleEvent.getContext().getEntityMetadata())
                    .containsEntry(
                            "producerExecutionId", action1Reused.getContext().getExecutionId())
                    .containsEntry("upstreamEventId", replayedInputEventId)
                    .containsEntry("upstreamActionName", "action1");
            assertThat(replayedOutputEvent.getContext().getEntityMetadata().get("eventId"))
                    .isEqualTo(originalOutputEventId);
            assertThat(replayedOutputEvent.getContext().getExecutionId()).isNull();
            assertThat(replayedOutputEvent.getContext().getEntityMetadata())
                    .containsEntry(
                            "producerExecutionId", action2Reused.getContext().getExecutionId())
                    .containsEntry("upstreamEventId", originalMiddleEventId)
                    .containsEntry("upstreamActionName", "action2");
        }
    }

    @Test
    void testReplayReappliesNewObjectMemoryUpdatesIntoEmptyState() throws Exception {
        AgentPlan agentPlan = TestAgent.getNestedMemoryAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);
        TestAgent.NESTED_MEMORY_ACTION_CALL_COUNTER.set(0);

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            assertThat(TestAgent.NESTED_MEMORY_ACTION_CALL_COUNTER.get()).isEqualTo(1);
        }

        // Simulate recovery from a checkpoint taken before the input was processed: the keyed
        // memory state is empty, but the completed ActionState survives in the store, so the
        // action is skipped and its memory updates are replayed. The newObject update must be
        // re-applied as an object creation — replaying it as set("user", null) would create a
        // null value leaf and the subsequent set("user.score", ...) replay would fail.
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput).hasSize(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(8L);
            assertThat(TestAgent.NESTED_MEMORY_ACTION_CALL_COUNTER.get())
                    .as("Completed action must not be re-executed during replay")
                    .isEqualTo(1);
        }
    }

    @Test
    void testReplayReappliesNewObjectMemoryUpdatesOverRestoredState() throws Exception {
        AgentPlan agentPlan = TestAgent.getNestedMemoryAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);
        TestAgent.NESTED_MEMORY_ACTION_CALL_COUNTER.set(0);
        OperatorSubtaskState snapshot;

        // Both inputs must share one Flink key so the second input's replay runs over the state
        // the first input left behind.
        KeySelector<Long, Long> constantKey = value -> 0L;

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        constantKey,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // First input for this key: the action creates the "user" object, and the checkpoint
            // taken afterwards persists it in the keyed memory state.
            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();
            snapshot = testHarness.snapshot(1L, 1L);

            // Second input for the same key: the action completes (its ActionState survives in
            // the store), but the job "fails" before the next checkpoint.
            testHarness.processElement(new StreamRecord<>(9L));
            operator.waitInFlightEventsFinished();

            assertThat(TestAgent.NESTED_MEMORY_ACTION_CALL_COUNTER.get()).isEqualTo(2);
        }

        // Recovery: the restored memory state already contains "user" as a nested object (from
        // the first input), and the second input is re-delivered. Its action is completed in the
        // ActionState store, so its memory updates are replayed against the restored state. The
        // newObject update must tolerate the already existing object — replaying it as
        // set("user", null) would throw "Cannot overwrite object with value" and crash-loop
        // recovery.
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        constantKey,
                        TypeInformation.of(Long.class))) {
            testHarness.initializeState(snapshot);
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(9L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput).hasSize(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(10L);
            assertThat(TestAgent.NESTED_MEMORY_ACTION_CALL_COUNTER.get())
                    .as("Completed action must not be re-executed during replay")
                    .isEqualTo(2);
        }
    }

    @Test
    void testWatermark() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAgentPlan(false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {

            final long initialTime = 0L;

            testHarness.open();

            // Process input data 1 with key 0
            testHarness.processWatermark(new Watermark(initialTime + 1));
            testHarness.processElement(new StreamRecord<>(0L, initialTime + 2));
            testHarness.processElement(new StreamRecord<>(0L, initialTime + 3));
            testHarness.processElement(new StreamRecord<>(1L, initialTime + 4));
            testHarness.processWatermark(new Watermark(initialTime + 5));
            testHarness.processElement(new StreamRecord<>(1L, initialTime + 6));
            testHarness.processElement(new StreamRecord<>(0L, initialTime + 7));
            testHarness.processElement(new StreamRecord<>(1L, initialTime + 8));
            testHarness.processWatermark(new Watermark(initialTime + 9));

            testHarness.endInput();
            testHarness.close();

            Object[] jobOutputQueue = testHarness.getOutput().toArray();
            assertThat(jobOutputQueue.length).isEqualTo(9);

            long lastWatermark = Long.MIN_VALUE;

            for (Object obj : jobOutputQueue) {
                if (obj instanceof StreamRecord) {
                    StreamRecord<?> streamRecord = (StreamRecord<?>) obj;
                    assertThat(streamRecord.getTimestamp()).isGreaterThan(lastWatermark);
                } else if (obj instanceof Watermark) {
                    Watermark watermark = (Watermark) obj;
                    assertThat(watermark.getTimestamp()).isGreaterThan(lastWatermark);
                    lastWatermark = watermark.getTimestamp();
                }
            }
        }
    }

    /** Tests that executeAsync works correctly. */
    @Test
    void testExecuteAsyncJavaAction() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getAsyncAgentPlan(false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Input value 5: asyncAction1 computes 5 * 10 = 50, action2 computes 50 * 2 = 100
            testHarness.processElement(new StreamRecord<>(5L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(100L);
        }
    }

    /**
     * Tests that multiple executeAsync calls can be chained together. Each async operation should
     * complete before the next one starts (serial execution).
     */
    @Test
    void testMultipleExecuteAsyncCalls() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(TestAgent.getAsyncAgentPlan(true), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Input value 7:
            // First async: 7 + 100 = 107
            // Second async: 107 * 2 = 214
            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(214L);
        }
    }

    /**
     * Tests that executeAsync works correctly with multiple keys processed concurrently. Each key
     * should complete its async operations independently.
     */
    @Test
    void testExecuteAsyncWithMultipleKeys() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getAsyncAgentPlan(false), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Process two elements with different keys
            // Key 3: asyncAction1 computes 3 * 10 = 30, action2 computes 30 * 2 = 60
            // Key 4: asyncAction1 computes 4 * 10 = 40, action2 computes 40 * 2 = 80
            testHarness.processElement(new StreamRecord<>(3L));
            testHarness.processElement(new StreamRecord<>(4L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(2);

            // Check both outputs exist (order may vary due to concurrent processing)
            List<Object> outputValues =
                    recordOutput.stream().map(StreamRecord::getValue).collect(Collectors.toList());
            assertThat(outputValues).containsExactlyInAnyOrder(60L, 80L);
        }
    }

    /** Tests that durableExecute (sync) works correctly. */
    @Test
    void testDurableExecuteSyncAction() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getDurableSyncAgentPlan(), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Input value 5: durableSyncAction computes 5 * 3 = 15
            testHarness.processElement(new StreamRecord<>(5L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(15L);
        }
    }

    /**
     * Tests that durableExecute with ActionStateStore can recover from cached results. This
     * verifies that on recovery, the durable execution returns cached results without re-executing
     * the supplier.
     */
    @Test
    void testDurableExecuteRecoveryFromCachedResult() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableSyncAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);

        // Reset the counter before the test
        TestAgent.DURABLE_CALL_COUNTER.set(0);

        // First execution - will execute the supplier and store the result
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            // 7 * 3 = 21
            assertThat(recordOutput.get(0).getValue()).isEqualTo(21L);

            // Verify action state was stored
            assertThat(actionStateStore.getKeyedActionStates()).isNotEmpty();

            // Verify supplier was called exactly once during first execution
            assertThat(TestAgent.DURABLE_CALL_COUNTER.get()).isEqualTo(1);
        }

        // Second execution with same action state store - should recover from cached result
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Process the same key - should recover from cached state
            testHarness.processElement(new StreamRecord<>(7L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            // Should get the same result (21) from recovery
            assertThat(recordOutput.get(0).getValue()).isEqualTo(21L);

            // CRITICAL: Verify supplier was NOT called during recovery - counter should still be 1
            assertThat(TestAgent.DURABLE_CALL_COUNTER.get())
                    .as("Supplier should NOT be called during recovery")
                    .isEqualTo(1);
        }
    }

    /**
     * Regression test: durable-store lookups must use the original typed key, never its string
     * form. The key-group segment embedded in every action-state record key is derived from the
     * typed key's hash, so a stringified lookup computes a different key-group at maxParallelism
     * greater than 1 and every recovery read misses, silently re-executing completed durable calls.
     * Harness maxParallelism of 1 masks this (all keys collapse to key-group 0), hence the
     * realistic maxParallelism here.
     */
    @Test
    void testDurableRecoveryHitsCacheWithTypedKeyAtRealisticMaxParallelism() throws Exception {
        final int maxParallelism = 128;
        final long key = 1L;
        // Fixture guard: the regression only manifests when the typed key and its string form
        // hash to different key-groups.
        assertThat(KeyGroupRangeAssignment.assignToKeyGroup(key, maxParallelism))
                .isNotEqualTo(
                        KeyGroupRangeAssignment.assignToKeyGroup(
                                String.valueOf(key), maxParallelism));

        AgentPlan agentPlan = TestAgent.getDurableSyncAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);
        TestAgent.DURABLE_CALL_COUNTER.set(0);

        for (int run = 0; run < 2; run++) {
            try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                    new KeyedOneInputStreamOperatorTestHarness<>(
                            new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                            (KeySelector<Long, Long>) value -> value,
                            TypeInformation.of(Long.class),
                            maxParallelism,
                            1,
                            0)) {
                testHarness.open();
                ActionExecutionOperator<Long, Object> operator =
                        (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

                testHarness.processElement(new StreamRecord<>(key));
                operator.waitInFlightEventsFinished();

                List<StreamRecord<Object>> recordOutput =
                        (List<StreamRecord<Object>>) testHarness.getRecordOutput();
                assertThat(recordOutput).hasSize(1);
                assertThat(recordOutput.get(0).getValue()).isEqualTo(key * 3);
            }
        }

        assertThat(TestAgent.DURABLE_CALL_COUNTER.get())
                .as("Second run must recover from the durable store instead of re-executing")
                .isEqualTo(1);
    }

    /**
     * Regression test for the recovery ownership check: the key-group embedded in a persisted
     * action-state record key is derived from the original typed key, and after rescaling it must
     * be accepted by exactly the subtask that Flink assigns that key to. Under the old scheme —
     * ownership recomputed by hashing the string form of the business key — the true owner (subtask
     * of Long(1)'s key-group) would have dropped its own record while a foreign subtask retained
     * it, re-executing completed actions and leaking orphan state.
     */
    @Test
    void testOwnershipFilterAcceptsTypedKeyGroupOnlyOnOwnerSubtask() throws Exception {
        final int maxParallelism = 128;
        final int parallelism = 2;
        final long key = 1L;
        AgentPlan agentPlan = TestAgent.getDurableSyncAgentPlan();

        // Phase 1: run with the typed key so the store holds records whose embedded key-group was
        // computed from Long(1), not from "1".
        InMemoryActionStateStore writerStore = new InMemoryActionStateStore(false);
        TestAgent.DURABLE_CALL_COUNTER.set(0);
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> writerHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, writerStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class),
                        maxParallelism,
                        1,
                        0)) {
            writerHarness.open();
            writerHarness.processElement(new StreamRecord<>(key));
            ((ActionExecutionOperator<Long, Object>) writerHarness.getOperator())
                    .waitInFlightEventsFinished();
        }

        List<String> persistedKeys =
                writerStore.getKeyedActionStates().values().stream()
                        .flatMap(states -> states.keySet().stream())
                        .collect(Collectors.toList());
        assertThat(persistedKeys).isNotEmpty();
        int embeddedKeyGroup = ActionStateUtil.parseKeyGroup(persistedKeys.get(0));
        assertThat(embeddedKeyGroup)
                .isEqualTo(KeyGroupRangeAssignment.assignToKeyGroup(key, maxParallelism));

        int ownerSubtask =
                KeyGroupRangeAssignment.computeOperatorIndexForKeyGroup(
                        maxParallelism, parallelism, embeddedKeyGroup);
        int stringDerivedKeyGroup =
                KeyGroupRangeAssignment.assignToKeyGroup(String.valueOf(key), maxParallelism);
        // Fixture guard: the string-derived key-group must land on the other subtask, mirroring
        // the original ownership bug.
        assertThat(
                        KeyGroupRangeAssignment.computeOperatorIndexForKeyGroup(
                                maxParallelism, parallelism, stringDerivedKeyGroup))
                .isNotEqualTo(ownerSubtask);

        // Phase 2: restart at parallelism 2 and capture the ownership filter each subtask
        // installs on its store during recovery.
        FilterCapturingActionStateStore ownerStore = new FilterCapturingActionStateStore();
        FilterCapturingActionStateStore nonOwnerStore = new FilterCapturingActionStateStore();
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> ownerHarness =
                        new KeyedOneInputStreamOperatorTestHarness<>(
                                new ActionExecutionOperatorFactory<>(agentPlan, true, ownerStore),
                                (KeySelector<Long, Long>) value -> value,
                                TypeInformation.of(Long.class),
                                maxParallelism,
                                parallelism,
                                ownerSubtask);
                KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> nonOwnerHarness =
                        new KeyedOneInputStreamOperatorTestHarness<>(
                                new ActionExecutionOperatorFactory<>(
                                        agentPlan, true, nonOwnerStore),
                                (KeySelector<Long, Long>) value -> value,
                                TypeInformation.of(Long.class),
                                maxParallelism,
                                parallelism,
                                1 - ownerSubtask)) {
            ownerHarness.open();
            nonOwnerHarness.open();

            assertThat(ownerStore.capturedOwnershipFilter).isNotNull();
            assertThat(nonOwnerStore.capturedOwnershipFilter).isNotNull();

            assertThat(ownerStore.capturedOwnershipFilter.test(embeddedKeyGroup))
                    .as("The subtask owning the typed key's key-group must retain the record")
                    .isTrue();
            assertThat(nonOwnerStore.capturedOwnershipFilter.test(embeddedKeyGroup))
                    .as("Every other subtask must drop the record")
                    .isFalse();
            assertThat(ownerStore.capturedOwnershipFilter.test(stringDerivedKeyGroup))
                    .as(
                            "String-derived key-group must not be owned by the typed key's owner;"
                                    + " otherwise the original string-hash ownership bug would be"
                                    + " undetectable")
                    .isFalse();
        }
    }

    /** Tests that durableExecute properly handles exceptions thrown by the supplier. */
    @Test
    void testDurableExecuteExceptionHandling() throws Exception {
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(
                                TestAgent.getDurableExceptionAgentPlan(), true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            // Reset counter
            TestAgent.EXCEPTION_CALL_COUNTER.set(0);

            testHarness.processElement(new StreamRecord<>(1L));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput.size()).isEqualTo(1);
            // Verify the error was caught and handled
            assertThat(recordOutput.get(0).getValue().toString()).contains("ERROR:");

            // Verify the supplier was called
            assertThat(TestAgent.EXCEPTION_CALL_COUNTER.get()).isEqualTo(1);
        }
    }

    /**
     * Tests that exception recovery works correctly - on recovery, the cached exception should be
     * re-thrown without calling the supplier again.
     */
    @Test
    void testDurableExecuteExceptionRecovery() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableExceptionAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);

        // Reset counter
        TestAgent.EXCEPTION_CALL_COUNTER.set(0);

        // First execution - will execute the supplier, throw exception, and store it
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(2L));
            operator.waitInFlightEventsFinished();

            // Verify supplier was called once
            assertThat(TestAgent.EXCEPTION_CALL_COUNTER.get()).isEqualTo(1);

            // Verify action state was stored
            assertThat(actionStateStore.getKeyedActionStates()).isNotEmpty();
        }

        // Second execution - should recover cached exception without calling supplier
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(2L));
            operator.waitInFlightEventsFinished();

            // CRITICAL: Verify supplier was NOT called during recovery
            assertThat(TestAgent.EXCEPTION_CALL_COUNTER.get())
                    .as("Supplier should NOT be called during exception recovery")
                    .isEqualTo(1);
        }
    }

    /**
     * Tests that durableExecute exception can be serialized and recovered correctly when the action
     * does NOT catch the exception (simulates built-in action behavior like ChatModelAction).
     *
     * <p>This test verifies that:
     *
     * <ul>
     *   <li>DurableExecutionException can be properly serialized by Jackson
     *   <li>On recovery, the cached exception is re-thrown without re-executing the supplier
     *   <li>The exception content (class name and message) is preserved
     * </ul>
     */
    @Test
    void testDurableExecuteExceptionRecoveryWithUncaughtException() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableExceptionUncaughtAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);

        // Reset counter
        TestAgent.UNCAUGHT_EXCEPTION_CALL_COUNTER.set(0);

        String firstExecutionExceptionChain = null;

        // First execution - will execute the supplier, throw exception, and store it
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));

            // This should throw because the exception is not caught in the action
            try {
                operator.waitInFlightEventsFinished();
            } catch (Exception e) {
                // Collect all exception messages in the chain
                firstExecutionExceptionChain = ExceptionUtils.stringifyException(e);
            }
        }

        // Verify supplier was called once
        assertThat(TestAgent.UNCAUGHT_EXCEPTION_CALL_COUNTER.get()).isEqualTo(1);

        // Verify exception was thrown and contains correct info somewhere in the chain
        assertThat(firstExecutionExceptionChain).isNotNull();
        assertThat(firstExecutionExceptionChain)
                .as("Exception chain should contain original class name")
                .contains("IllegalStateException");
        assertThat(firstExecutionExceptionChain)
                .as("Exception chain should contain original message")
                .contains("Simulated LLM failure");

        // Verify action state was stored with call result
        assertThat(actionStateStore.getKeyedActionStates()).isNotEmpty();

        String recoveryExceptionChain = null;

        // Second execution - should recover cached exception without calling supplier
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));

            try {
                operator.waitInFlightEventsFinished();
            } catch (Exception e) {
                // Collect all exception messages in the chain
                recoveryExceptionChain = ExceptionUtils.stringifyException(e);
            }
        }

        // CRITICAL: Verify supplier was NOT called during recovery
        assertThat(TestAgent.UNCAUGHT_EXCEPTION_CALL_COUNTER.get())
                .as("Supplier should NOT be called during exception recovery")
                .isEqualTo(1);

        // Verify recovered exception contains correct information in the chain
        assertThat(recoveryExceptionChain).isNotNull();
        assertThat(recoveryExceptionChain)
                .as("Recovered exception chain should contain original class name")
                .contains("IllegalStateException");
        assertThat(recoveryExceptionChain)
                .as("Recovered exception chain should contain original message")
                .contains("Simulated LLM failure");
    }

    /**
     * Tests that durableExecuteAsync exception can be serialized and recovered correctly.
     *
     * <p>This test verifies async exception handling works the same way as sync.
     */
    @Test
    void testDurableExecuteAsyncExceptionRecovery() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableAsyncExceptionAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);

        // Reset counter
        TestAgent.ASYNC_EXCEPTION_CALL_COUNTER.set(0);

        String firstExecutionExceptionChain = null;

        // First execution - will execute the async supplier, throw exception, and store it
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));

            try {
                operator.waitInFlightEventsFinished();
            } catch (Exception e) {
                firstExecutionExceptionChain = ExceptionUtils.stringifyException(e);
            }
        }

        // Verify supplier was called once
        assertThat(TestAgent.ASYNC_EXCEPTION_CALL_COUNTER.get()).isEqualTo(1);

        // Verify exception was thrown
        assertThat(firstExecutionExceptionChain).isNotNull();
        assertThat(firstExecutionExceptionChain)
                .as("Exception chain should contain original message")
                .contains("Async operation failed");

        // Verify action state was stored
        assertThat(actionStateStore.getKeyedActionStates()).isNotEmpty();

        String recoveryExceptionChain = null;

        // Second execution - should recover cached exception without calling supplier
        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(1L));

            try {
                operator.waitInFlightEventsFinished();
            } catch (Exception e) {
                recoveryExceptionChain = ExceptionUtils.stringifyException(e);
            }
        }

        // CRITICAL: Verify supplier was NOT called during recovery
        assertThat(TestAgent.ASYNC_EXCEPTION_CALL_COUNTER.get())
                .as("Supplier should NOT be called during async exception recovery")
                .isEqualTo(1);

        // Verify recovered exception contains correct information
        assertThat(recoveryExceptionChain).isNotNull();
        assertThat(recoveryExceptionChain)
                .as("Recovered exception chain should contain original message")
                .contains("Async operation failed");
    }

    @Test
    void testDurableExecuteReconcilableRecoverySuccess() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableReconcilableAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false, 1);
        long key = 1L;
        long input = 1L;
        TestAgent.RECONCILABLE_RECOVERY_BEHAVIOR = TestAgent.ReconcileBehavior.SUCCESS;
        TestAgent.RECONCILABLE_RECOVERY_RESULT = 42L;

        seedActionState(
                actionStateStore,
                key,
                input,
                agentPlan,
                "durableReconcilableAction",
                actionStateWithCallResults(CallResult.pending("reconcilable-call")));

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(input));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput).hasSize(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(42L);
        }

        assertThat(TestAgent.RECONCILABLE_CALL_COUNTER.get()).isZero();
        assertThat(TestAgent.RECONCILABLE_RECONCILE_COUNTER.get()).isEqualTo(1);

        ActionState persistedState =
                getStoredActionState(
                        actionStateStore, key, input, agentPlan, "durableReconcilableAction");
        assertThat(persistedState.isCompleted()).isTrue();
        assertThat(persistedState.getCallResults()).isEmpty();
    }

    @Test
    void testDurableExecuteReconcilableRecoveryException() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableReconcilableAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false, 1);
        long key = 2L;
        long input = 2L;
        TestAgent.RECONCILABLE_RECOVERY_BEHAVIOR = TestAgent.ReconcileBehavior.EXCEPTION;
        TestAgent.RECONCILABLE_EXCEPTION_MESSAGE = "reconcile unavailable";

        seedActionState(
                actionStateStore,
                key,
                input,
                agentPlan,
                "durableReconcilableAction",
                actionStateWithCallResults(CallResult.pending("reconcilable-call")));

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(input));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput).hasSize(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo("ERROR:reconcile unavailable");
        }

        assertThat(TestAgent.RECONCILABLE_CALL_COUNTER.get()).isZero();
        assertThat(TestAgent.RECONCILABLE_RECONCILE_COUNTER.get()).isEqualTo(1);

        ActionState persistedState =
                getStoredActionState(
                        actionStateStore, key, input, agentPlan, "durableReconcilableAction");
        assertThat(persistedState.isCompleted()).isTrue();
        assertThat(persistedState.getCallResults()).isEmpty();
    }

    @Test
    void testDurableExecuteReconcilableRecoveryMismatchStartsNewCall() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableReconcilableAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false);
        long key = 4L;
        long input = 4L;

        seedActionState(
                actionStateStore,
                key,
                input,
                agentPlan,
                "durableReconcilableAction",
                actionStateWithCallResults(CallResult.pending("stale-call")));

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(input));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput).hasSize(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(20L);
        }

        assertThat(TestAgent.RECONCILABLE_CALL_COUNTER.get()).isEqualTo(1);
        assertThat(TestAgent.RECONCILABLE_RECONCILE_COUNTER.get()).isZero();

        ActionState persistedState =
                getStoredActionState(
                        actionStateStore, key, input, agentPlan, "durableReconcilableAction");
        assertThat(persistedState.isCompleted()).isTrue();
        assertThat(persistedState.getCallResults()).isEmpty();
    }

    @Test
    void testDurableExecuteRecoveryMixedCompletionOnlyAndReconcilableCalls() throws Exception {
        AgentPlan agentPlan = TestAgent.getDurableMixedRecoveryAgentPlan();
        InMemoryActionStateStore actionStateStore = new InMemoryActionStateStore(false, 1);
        long key = 1L;
        long input = 1L;
        TestAgent.MIXED_RECONCILE_BEHAVIOR = TestAgent.ReconcileBehavior.SUCCESS;
        TestAgent.MIXED_RECONCILE_RESULT = 50L;

        seedActionState(
                actionStateStore,
                key,
                input,
                agentPlan,
                "durableMixedRecoveryAction",
                actionStateWithCallResults(
                        new CallResult("mixed-legacy-call", OBJECT_MAPPER.writeValueAsBytes(11L)),
                        CallResult.pending("mixed-reconcilable-call")));

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(agentPlan, true, actionStateStore),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();
            ActionExecutionOperator<Long, Object> operator =
                    (ActionExecutionOperator<Long, Object>) testHarness.getOperator();

            testHarness.processElement(new StreamRecord<>(input));
            operator.waitInFlightEventsFinished();

            List<StreamRecord<Object>> recordOutput =
                    (List<StreamRecord<Object>>) testHarness.getRecordOutput();
            assertThat(recordOutput).hasSize(1);
            assertThat(recordOutput.get(0).getValue()).isEqualTo(61L);
        }

        assertThat(TestAgent.MIXED_LEGACY_CALL_COUNTER.get()).isZero();
        assertThat(TestAgent.MIXED_RECONCILABLE_CALL_COUNTER.get()).isZero();
        assertThat(TestAgent.MIXED_RECONCILE_COUNTER.get()).isEqualTo(1);

        ActionState persistedState =
                getStoredActionState(
                        actionStateStore, key, input, agentPlan, "durableMixedRecoveryAction");
        assertThat(persistedState.isCompleted()).isTrue();
        assertThat(persistedState.getCallResults()).isEmpty();
    }

    public static class TestAgent {

        private static final String ATTACHMENT_EVENT_TYPE = "AttachmentEvent";
        private static final String ATTACHMENT_KEY = "payload";

        /** Counter to track how many times the durable supplier is executed. */
        public static final java.util.concurrent.atomic.AtomicInteger DURABLE_CALL_COUNTER =
                new java.util.concurrent.atomic.AtomicInteger(0);

        /** Counters used to verify that completed Actions are not re-executed during replay. */
        public static final java.util.concurrent.atomic.AtomicInteger ACTION1_CALL_COUNTER =
                new java.util.concurrent.atomic.AtomicInteger(0);

        public static final java.util.concurrent.atomic.AtomicInteger ACTION2_CALL_COUNTER =
                new java.util.concurrent.atomic.AtomicInteger(0);

        public static final java.util.concurrent.atomic.AtomicBoolean FOLLOWING_ACTION_EXECUTED =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        public static final java.util.concurrent.atomic.AtomicInteger
                NESTED_MEMORY_ACTION_CALL_COUNTER =
                        new java.util.concurrent.atomic.AtomicInteger(0);

        public static volatile CountDownLatch BOTH_SIBLING_ASYNC_STARTED;
        public static volatile CountDownLatch SIBLING_ACTION_A_ALLOW;
        public static volatile CountDownLatch SIBLING_ACTION_B_ALLOW;
        public static volatile CountDownLatch SIBLING_B_ACTION_RETURNING;

        public static volatile CountDownLatch SINGLE_ASYNC_STARTED;
        public static volatile CountDownLatch SINGLE_ASYNC_ALLOW;

        public static final java.util.concurrent.atomic.AtomicInteger EXCEPTION_CALL_COUNTER =
                new java.util.concurrent.atomic.AtomicInteger(0);

        public static final java.util.concurrent.atomic.AtomicInteger RECONCILABLE_CALL_COUNTER =
                new java.util.concurrent.atomic.AtomicInteger(0);

        public static final java.util.concurrent.atomic.AtomicInteger
                RECONCILABLE_RECONCILE_COUNTER = new java.util.concurrent.atomic.AtomicInteger(0);

        public static volatile ReconcileBehavior RECONCILABLE_RECOVERY_BEHAVIOR =
                ReconcileBehavior.SUCCESS;

        public static volatile long RECONCILABLE_RECOVERY_RESULT = 42L;

        public static volatile String RECONCILABLE_EXCEPTION_MESSAGE = "reconcile unavailable";

        public static final java.util.concurrent.atomic.AtomicInteger MIXED_LEGACY_CALL_COUNTER =
                new java.util.concurrent.atomic.AtomicInteger(0);

        public static final java.util.concurrent.atomic.AtomicInteger
                MIXED_RECONCILABLE_CALL_COUNTER = new java.util.concurrent.atomic.AtomicInteger(0);

        public static final java.util.concurrent.atomic.AtomicInteger MIXED_RECONCILE_COUNTER =
                new java.util.concurrent.atomic.AtomicInteger(0);

        public static volatile ReconcileBehavior MIXED_RECONCILE_BEHAVIOR =
                ReconcileBehavior.SUCCESS;

        public static volatile long MIXED_RECONCILE_RESULT = 50L;

        /**
         * Counter to track how many times the uncaught exception supplier is executed. Used to
         * verify that on recovery, the supplier is not re-executed.
         */
        public static final java.util.concurrent.atomic.AtomicInteger
                UNCAUGHT_EXCEPTION_CALL_COUNTER = new java.util.concurrent.atomic.AtomicInteger(0);

        /**
         * Counter to track how many times the async exception supplier is executed. Used to verify
         * that on recovery, the supplier is not re-executed.
         */
        public static final java.util.concurrent.atomic.AtomicInteger ASYNC_EXCEPTION_CALL_COUNTER =
                new java.util.concurrent.atomic.AtomicInteger(0);

        public static class MiddleEvent extends Event {
            public static final String EVENT_TYPE = "MiddleEvent";

            public Long num;

            public MiddleEvent(Long num) {
                super(EVENT_TYPE);
                this.num = num;
            }

            public Long getNum() {
                return num;
            }
        }

        public static void action1(Event event, RunnerContext context) {
            ACTION1_CALL_COUNTER.incrementAndGet();
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            try {
                MemoryObject mem = context.getShortTermMemory();
                mem.set("tmp", inputData + 1);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            context.sendEvent(new MiddleEvent(inputData + 1));
        }

        /** Sends an InputEvent for input 1 and an OutputEvent for any other input. */
        public static void emitChildInputOnce(Event event, RunnerContext context) {
            Long input = (Long) InputEvent.fromEvent(event).getInput();
            if (input == 1L) {
                context.sendEvent(new InputEvent(2L));
            } else {
                context.sendEvent(new OutputEvent(input));
            }
        }

        public static void sendEventAttachment(Event event, RunnerContext context) {
            Event attachmentEvent = new Event(ATTACHMENT_EVENT_TYPE);
            attachmentEvent.setAttachment(
                    ATTACHMENT_KEY, Map.of("value", InputEvent.fromEvent(event).getInput()));
            context.sendEvent(attachmentEvent);
        }

        public static void receiveEventAttachment(Event event, RunnerContext context) {
            Object attachment = event.getAttachment(ATTACHMENT_KEY);
            event.setAttachment(ATTACHMENT_KEY, "mutated-by-action");
            context.sendEvent(new OutputEvent(attachment));
        }

        public static void action2(MiddleEvent event, RunnerContext context) {
            ACTION2_CALL_COUNTER.incrementAndGet();
            try {
                MemoryObject mem = context.getShortTermMemory();
                Long tmp = (Long) mem.get("tmp").getValue();
                context.sendEvent(new OutputEvent(tmp * 2));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public static void nestedMemoryAction(Event event, RunnerContext context) {
            NESTED_MEMORY_ACTION_CALL_COUNTER.incrementAndGet();
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            try {
                MemoryObject mem = context.getShortTermMemory();
                mem.newObject("user");
                mem.set("user.score", inputData + 1);
                context.sendEvent(new OutputEvent(inputData + 1));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public static void action3(MiddleEvent event, RunnerContext context) {
            // To test disallows memory access from non-mailbox threads.
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<Long> future =
                        executor.submit(
                                () -> (Long) context.getShortTermMemory().get("tmp").getValue());
                Long tmp = future.get();
                context.sendEvent(new OutputEvent(tmp * 2));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            } finally {
                executor.shutdownNow();
            }
        }

        public static void bestEffortMemoryObservationAction(Event event, RunnerContext context) {
            Long input = (Long) InputEvent.fromEvent(event).getInput();
            try {
                context.getShortTermMemory().set("valid", input);
                context.getShortTermMemory().set("kryo-only", new KryoOnlyObservationValue());
                context.getShortTermMemory().set("non-finite", Double.NaN);
                context.sendEvent(new OutputEvent(input));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        private static final class KryoOnlyObservationValue implements Serializable {
            private static final long serialVersionUID = 1L;
            private final Object value = new Object();
        }

        private static <T> DurableCallable<T> durableCallable(
                String id, Class<T> resultClass, Callable<T> callSupplier) {
            return new DurableCallable<T>() {
                @Override
                public String getId() {
                    return id;
                }

                @Override
                public Class<T> getResultClass() {
                    return resultClass;
                }

                @Override
                public T call() throws Exception {
                    return callSupplier.call();
                }
            };
        }

        public static void siblingActionA(Event event, RunnerContext context) {
            try {
                runSiblingAction("sibling-A", event, context, SIBLING_ACTION_A_ALLOW, false);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public static void siblingActionB(Event event, RunnerContext context) {
            try {
                runSiblingAction("sibling-B", event, context, SIBLING_ACTION_B_ALLOW, true);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        private static void runSiblingAction(
                String actionId,
                Event event,
                RunnerContext context,
                CountDownLatch allowLatch,
                boolean recordReturn)
                throws Exception {
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            Long result =
                    context.durableExecuteAsync(
                                    durableCallable(
                                            actionId,
                                            Long.class,
                                            () -> {
                                                BOTH_SIBLING_ASYNC_STARTED.countDown();
                                                awaitLatch(allowLatch);
                                                return inputData;
                                            }))
                            .await();
            context.sendEvent(new OutputEvent(actionId));
            if (recordReturn) {
                SIBLING_B_ACTION_RETURNING.countDown();
            }
        }

        private static void awaitLatch(CountDownLatch latch) throws Exception {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for sibling action release");
            }
        }

        public static void resetSiblingParallelFixture() {
            BOTH_SIBLING_ASYNC_STARTED = new CountDownLatch(2);
            SIBLING_ACTION_A_ALLOW = new CountDownLatch(1);
            SIBLING_ACTION_B_ALLOW = new CountDownLatch(1);
            SIBLING_B_ACTION_RETURNING = new CountDownLatch(1);
        }

        public static void resetSingleAsyncFixture() {
            resetSingleAsyncFixture(1);
        }

        /**
         * Same fixture, but {@code SINGLE_ASYNC_STARTED} opens only after {@code startedCount}
         * actions have reached the async stage. A test that has to know the whole worker pool is
         * parked -- because what it is arranging is a task no worker is left to pull -- sizes this
         * to the pool; awaiting the latch is then the proof of saturation rather than a guess.
         */
        public static void resetSingleAsyncFixture(int startedCount) {
            SINGLE_ASYNC_STARTED = new CountDownLatch(startedCount);
            SINGLE_ASYNC_ALLOW = new CountDownLatch(1);
        }

        /**
         * Single latch-controlled async action: signals when it enters the async stage, then blocks
         * until released, so a test can hold the task in-flight (pulled from the durable queue,
         * result not yet committed) across a checkpoint.
         */
        public static void singleAsyncAction(Event event, RunnerContext context) {
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            try {
                Long result =
                        context.durableExecuteAsync(
                                        durableCallable(
                                                "single-async",
                                                Long.class,
                                                () -> {
                                                    SINGLE_ASYNC_STARTED.countDown();
                                                    awaitLatch(SINGLE_ASYNC_ALLOW);
                                                    return inputData * 2;
                                                }))
                                .await();
                context.sendEvent(new OutputEvent(result));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public static void pendingEventsSingleAction(Event event, RunnerContext context) {
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            context.sendEvent(new OutputEvent("single-" + inputData));
        }

        private static <T> DurableCallable<T> reconcilableDurableCallable(
                String id,
                Class<T> resultClass,
                Callable<T> callSupplier,
                Callable<T> reconcileSupplier) {
            return new DurableCallable<T>() {
                @Override
                public String getId() {
                    return id;
                }

                @Override
                public Class<T> getResultClass() {
                    return resultClass;
                }

                @Override
                public T call() throws Exception {
                    return callSupplier.call();
                }

                @Override
                public Callable<T> reconciler() {
                    return reconcileSupplier;
                }
            };
        }

        public static void asyncAction1(Event event, RunnerContext context) {
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            try {
                Long result =
                        context.durableExecuteAsync(
                                        durableCallable(
                                                "async-multiply",
                                                Long.class,
                                                () -> {
                                                    try {
                                                        Thread.sleep(50);
                                                    } catch (InterruptedException e) {
                                                        Thread.currentThread().interrupt();
                                                    }
                                                    return inputData * 10;
                                                }))
                                .await();

                MemoryObject mem = context.getShortTermMemory();
                mem.set("tmp", result);
                context.sendEvent(new MiddleEvent(result));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public static void multiAsyncAction(Event event, RunnerContext context) {
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            try {
                Long result1 =
                        context.durableExecuteAsync(
                                        durableCallable(
                                                "async-add",
                                                Long.class,
                                                () -> {
                                                    try {
                                                        Thread.sleep(30);
                                                    } catch (InterruptedException e) {
                                                        Thread.currentThread().interrupt();
                                                    }
                                                    return inputData + 100;
                                                }))
                                .await();

                Long result2 =
                        context.durableExecuteAsync(
                                        durableCallable(
                                                "async-multiply",
                                                Long.class,
                                                () -> {
                                                    try {
                                                        Thread.sleep(30);
                                                    } catch (InterruptedException e) {
                                                        Thread.currentThread().interrupt();
                                                    }
                                                    return result1 * 2;
                                                }))
                                .await();

                MemoryObject mem = context.getShortTermMemory();
                mem.set("multiAsyncResult", result2);
                context.sendEvent(new OutputEvent(result2));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public static void durableSyncAction(Event event, RunnerContext context) {
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            try {
                Long result =
                        context.durableExecute(
                                durableCallable(
                                        "sync-compute",
                                        Long.class,
                                        () -> {
                                            DURABLE_CALL_COUNTER.incrementAndGet();
                                            return inputData * 3;
                                        }));

                context.sendEvent(new OutputEvent(result));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public enum ReconcileBehavior {
            SUCCESS,
            EXCEPTION
        }

        public static void durableExceptionAction(Event event, RunnerContext context) {
            try {
                context.durableExecute(
                        durableCallable(
                                "exception-action",
                                String.class,
                                () -> {
                                    EXCEPTION_CALL_COUNTER.incrementAndGet();
                                    throw new RuntimeException(
                                            "Test exception from durableExecute");
                                }));
            } catch (Exception e) {
                context.sendEvent(new OutputEvent("ERROR:" + e.getMessage()));
            }
        }

        public static void durableReconcilableAction(Event event, RunnerContext context) {
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            try {
                Long result =
                        context.durableExecute(
                                reconcilableDurableCallable(
                                        "reconcilable-call",
                                        Long.class,
                                        () -> {
                                            RECONCILABLE_CALL_COUNTER.incrementAndGet();
                                            return inputData * 5;
                                        },
                                        () -> {
                                            RECONCILABLE_RECONCILE_COUNTER.incrementAndGet();
                                            switch (RECONCILABLE_RECOVERY_BEHAVIOR) {
                                                case SUCCESS:
                                                    return RECONCILABLE_RECOVERY_RESULT;
                                                case EXCEPTION:
                                                    throw new IllegalStateException(
                                                            RECONCILABLE_EXCEPTION_MESSAGE);
                                            }
                                            throw new IllegalStateException(
                                                    "Unsupported reconcile behavior");
                                        }));
                context.sendEvent(new OutputEvent(result));
            } catch (Exception e) {
                context.sendEvent(new OutputEvent("ERROR:" + e.getMessage()));
            }
        }

        public static void durableMixedRecoveryAction(Event event, RunnerContext context) {
            Long inputData = (Long) InputEvent.fromEvent(event).getInput();
            try {
                Long firstResult =
                        context.durableExecute(
                                durableCallable(
                                        "mixed-legacy-call",
                                        Long.class,
                                        () -> {
                                            MIXED_LEGACY_CALL_COUNTER.incrementAndGet();
                                            return inputData + 10;
                                        }));
                Long secondResult =
                        context.durableExecute(
                                reconcilableDurableCallable(
                                        "mixed-reconcilable-call",
                                        Long.class,
                                        () -> {
                                            MIXED_RECONCILABLE_CALL_COUNTER.incrementAndGet();
                                            return firstResult * 2;
                                        },
                                        () -> {
                                            MIXED_RECONCILE_COUNTER.incrementAndGet();
                                            switch (MIXED_RECONCILE_BEHAVIOR) {
                                                case SUCCESS:
                                                    return MIXED_RECONCILE_RESULT;
                                                case EXCEPTION:
                                                    throw new IllegalStateException(
                                                            "mixed reconcile failed");
                                            }
                                            throw new IllegalStateException(
                                                    "Unsupported reconcile behavior");
                                        }));
                context.sendEvent(new OutputEvent(firstResult + secondResult));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public static class LinkageErrorAction {
            static {
                if (shouldThrowLinkageError()) {
                    throw new NoClassDefFoundError("synthetic missing runtime dependency");
                }
            }

            private static boolean shouldThrowLinkageError() {
                return true;
            }

            public static void action(Event event, RunnerContext context) {}
        }

        public static void failingActionAfterLtm(Event event, RunnerContext context) {
            try {
                context.getLongTermMemory()
                        .getMemorySet("notes")
                        .add(List.of("previous action"), null);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            throw new IllegalStateException("first action failed after LTM");
        }

        public static void followingAction(Event event, RunnerContext context) {
            FOLLOWING_ACTION_EXECUTED.set(true);
        }

        public static void resetReconcilableRecoveryFixture() {
            RECONCILABLE_CALL_COUNTER.set(0);
            RECONCILABLE_RECONCILE_COUNTER.set(0);
            RECONCILABLE_RECOVERY_BEHAVIOR = ReconcileBehavior.SUCCESS;
            RECONCILABLE_RECOVERY_RESULT = 42L;
            RECONCILABLE_EXCEPTION_MESSAGE = "reconcile unavailable";
        }

        public static void resetMixedRecoveryFixture() {
            MIXED_LEGACY_CALL_COUNTER.set(0);
            MIXED_RECONCILABLE_CALL_COUNTER.set(0);
            MIXED_RECONCILE_COUNTER.set(0);
            MIXED_RECONCILE_BEHAVIOR = ReconcileBehavior.SUCCESS;
            MIXED_RECONCILE_RESULT = 50L;
        }

        public static AgentPlan getAgentPlan(boolean testMemoryAccessOutOfMailbox) {
            return getAgentPlanWithConfig(new AgentConfiguration(), testMemoryAccessOutOfMailbox);
        }

        public static AgentPlan getEventAttachmentAgentPlan() {
            try {
                Action sendAction =
                        new Action(
                                "sendEventAttachment",
                                new JavaFunction(
                                        TestAgent.class,
                                        "sendEventAttachment",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Action receiveAction =
                        new Action(
                                "receiveEventAttachment",
                                new JavaFunction(
                                        TestAgent.class,
                                        "receiveEventAttachment",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(ATTACHMENT_EVENT_TYPE));
                return new AgentPlan(
                        Map.of(
                                sendAction.getName(), sendAction,
                                receiveAction.getName(), receiveAction));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getSiblingParallelAgentPlan(AgentConfiguration config) {
            try {
                Action siblingA =
                        new Action(
                                "sibling-A",
                                new JavaFunction(
                                        TestAgent.class,
                                        "siblingActionA",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Action siblingB =
                        new Action(
                                "sibling-B",
                                new JavaFunction(
                                        TestAgent.class,
                                        "siblingActionB",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Map<String, Action> actions = new HashMap<>();
                actions.put(siblingA.getName(), siblingA);
                actions.put(siblingB.getName(), siblingB);
                return new AgentPlan(actions, new HashMap<>(), config);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getSingleAsyncAgentPlan(AgentConfiguration config) {
            try {
                Action action =
                        new Action(
                                "single-async",
                                new JavaFunction(
                                        TestAgent.class,
                                        "singleAsyncAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Map<String, Action> actions = new HashMap<>();
                actions.put(action.getName(), action);
                return new AgentPlan(actions, new HashMap<>(), config);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getPendingEventsSingleActionPlan(AgentConfiguration config) {
            try {
                Action action =
                        new Action(
                                "pending-events-single",
                                new JavaFunction(
                                        TestAgent.class,
                                        "pendingEventsSingleAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Map<String, Action> actions = new HashMap<>();
                actions.put(action.getName(), action);
                return new AgentPlan(actions, new HashMap<>(), config);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getPythonOnlyAgentPlan() throws Exception {
            Action pythonAction =
                    new Action(
                            "pythonAction",
                            new PythonFunction("module", "pythonAction"),
                            Collections.singletonList(InputEvent.EVENT_TYPE));
            Map<String, Action> actions = new HashMap<>();
            actions.put(pythonAction.getName(), pythonAction);
            return new AgentPlan(actions, new HashMap<>());
        }

        public static AgentPlan getMixedJavaPythonAgentPlan() throws Exception {
            AgentPlan javaPlan = getAgentPlan(false);
            AgentPlan pythonPlan = getPythonOnlyAgentPlan();
            Map<String, Action> actions = new HashMap<>(javaPlan.getActions());
            actions.putAll(pythonPlan.getActions());
            return new AgentPlan(actions, new HashMap<>());
        }

        public static AgentPlan getAgentPlanWithConfig(AgentConfiguration config) {
            return getAgentPlanWithConfig(config, false);
        }

        private static AgentPlan getAgentPlanWithConfig(
                AgentConfiguration config, boolean testMemoryAccessOutOfMailbox) {
            try {
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                Action action1 =
                        new Action(
                                "action1",
                                new JavaFunction(
                                        TestAgent.class,
                                        "action1",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Action action2 =
                        new Action(
                                "action2",
                                new JavaFunction(
                                        TestAgent.class,
                                        "action2",
                                        new Class<?>[] {MiddleEvent.class, RunnerContext.class}),
                                Collections.singletonList(MiddleEvent.EVENT_TYPE));
                actionsByEvent.put(InputEvent.EVENT_TYPE, Collections.singletonList(action1));
                actionsByEvent.put(MiddleEvent.EVENT_TYPE, Collections.singletonList(action2));
                Map<String, Action> actions = new HashMap<>();
                actions.put(action1.getName(), action1);
                actions.put(action2.getName(), action2);

                if (testMemoryAccessOutOfMailbox) {
                    Action action3 =
                            new Action(
                                    "action3",
                                    new JavaFunction(
                                            TestAgent.class,
                                            "action3",
                                            new Class<?>[] {
                                                MiddleEvent.class, RunnerContext.class
                                            }),
                                    Collections.singletonList(MiddleEvent.EVENT_TYPE));
                    actionsByEvent.put(MiddleEvent.EVENT_TYPE, Collections.singletonList(action3));
                    actions.put(action3.getName(), action3);
                }

                return new AgentPlan(actions, new HashMap<>(), config);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        /** Creates an AgentPlan with a single action that creates a nested memory object. */
        public static AgentPlan getNestedMemoryAgentPlan() {
            try {
                Action nestedMemoryAction =
                        new Action(
                                "nestedMemoryAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "nestedMemoryAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                actionsByEvent.put(
                        InputEvent.EVENT_TYPE, Collections.singletonList(nestedMemoryAction));
                Map<String, Action> actions = new HashMap<>();
                actions.put(nestedMemoryAction.getName(), nestedMemoryAction);
                return new AgentPlan(actions, new HashMap<>(), new AgentConfiguration());
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        /**
         * Creates an AgentPlan for testing async execution.
         *
         * @param useMultiAsync if true, uses multiAsyncAction which chains multiple async calls
         * @return AgentPlan configured with async actions
         */
        public static AgentPlan getAsyncAgentPlan(boolean useMultiAsync) {
            try {
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                Map<String, Action> actions = new HashMap<>();

                if (useMultiAsync) {
                    // Use multiAsyncAction that chains multiple executeAsync calls
                    Action multiAsyncAction =
                            new Action(
                                    "multiAsyncAction",
                                    new JavaFunction(
                                            TestAgent.class,
                                            "multiAsyncAction",
                                            new Class<?>[] {Event.class, RunnerContext.class}),
                                    Collections.singletonList(InputEvent.EVENT_TYPE));
                    actionsByEvent.put(
                            InputEvent.EVENT_TYPE, Collections.singletonList(multiAsyncAction));
                    actions.put(multiAsyncAction.getName(), multiAsyncAction);
                } else {
                    // Use asyncAction1 -> action2 chain
                    Action asyncAction1 =
                            new Action(
                                    "asyncAction1",
                                    new JavaFunction(
                                            TestAgent.class,
                                            "asyncAction1",
                                            new Class<?>[] {Event.class, RunnerContext.class}),
                                    Collections.singletonList(InputEvent.EVENT_TYPE));
                    Action action2 =
                            new Action(
                                    "action2",
                                    new JavaFunction(
                                            TestAgent.class,
                                            "action2",
                                            new Class<?>[] {
                                                MiddleEvent.class, RunnerContext.class
                                            }),
                                    Collections.singletonList(MiddleEvent.EVENT_TYPE));
                    actionsByEvent.put(
                            InputEvent.EVENT_TYPE, Collections.singletonList(asyncAction1));
                    actionsByEvent.put(MiddleEvent.EVENT_TYPE, Collections.singletonList(action2));
                    actions.put(asyncAction1.getName(), asyncAction1);
                    actions.put(action2.getName(), action2);
                }

                return new AgentPlan(actions, new HashMap<>());
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getDurableSyncAgentPlan() {
            try {
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                Map<String, Action> actions = new HashMap<>();

                Action durableSyncAction =
                        new Action(
                                "durableSyncAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "durableSyncAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                actionsByEvent.put(
                        InputEvent.EVENT_TYPE, Collections.singletonList(durableSyncAction));
                actions.put(durableSyncAction.getName(), durableSyncAction);

                return new AgentPlan(actions, new HashMap<>());
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getDurableReconcilableAgentPlan() {
            try {
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                Map<String, Action> actions = new HashMap<>();

                Action reconcilableAction =
                        new Action(
                                "durableReconcilableAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "durableReconcilableAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                actionsByEvent.put(
                        InputEvent.EVENT_TYPE, Collections.singletonList(reconcilableAction));
                actions.put(reconcilableAction.getName(), reconcilableAction);

                return new AgentPlan(actions, new HashMap<>());
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getDurableMixedRecoveryAgentPlan() {
            try {
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                Map<String, Action> actions = new HashMap<>();

                Action mixedRecoveryAction =
                        new Action(
                                "durableMixedRecoveryAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "durableMixedRecoveryAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                actionsByEvent.put(
                        InputEvent.EVENT_TYPE, Collections.singletonList(mixedRecoveryAction));
                actions.put(mixedRecoveryAction.getName(), mixedRecoveryAction);

                return new AgentPlan(actions, new HashMap<>());
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getDurableExceptionAgentPlan() {
            try {
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                Map<String, Action> actions = new HashMap<>();

                Action exceptionAction =
                        new Action(
                                "durableExceptionAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "durableExceptionAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                actionsByEvent.put(
                        InputEvent.EVENT_TYPE, Collections.singletonList(exceptionAction));
                actions.put(exceptionAction.getName(), exceptionAction);

                return new AgentPlan(actions, new HashMap<>());
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static void requestLinkageErrorTool(Event event, RunnerContext context) {
            Map<String, Object> function = new HashMap<>();
            function.put("name", "linkageErrorTool");
            function.put("arguments", new HashMap<String, Object>());
            Map<String, Object> toolCall = new HashMap<>();
            toolCall.put("id", "call-1");
            toolCall.put("function", function);
            context.sendEvent(
                    new ToolRequestEvent(
                            "tool-model",
                            List.of(
                                    new org.apache.flink.agents.api.chat.messages.ToolCallBlock(
                                            "call-1", "linkageErrorTool", Map.of()))));
        }

        public static String linkageErrorTool() {
            throw new NoClassDefFoundError("synthetic missing runtime dependency");
        }

        public static AgentPlan getLinkageErrorAgentPlan() {
            try {
                Map<String, Action> actions = new HashMap<>();

                Action errorAction =
                        new Action(
                                "linkageErrorAction",
                                new JavaFunction(
                                        LinkageErrorAction.class,
                                        "action",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                actions.put(errorAction.getName(), errorAction);

                return new AgentPlan(actions);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getLinkageErrorToolAgentPlan() {
            try {
                Action requestAction =
                        new Action(
                                "requestLinkageErrorTool",
                                new JavaFunction(
                                        TestAgent.class,
                                        "requestLinkageErrorTool",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Action toolCallAction = ToolCallAction.getToolCallAction();
                Map<String, Action> actions = new LinkedHashMap<>();
                actions.put(requestAction.getName(), requestAction);
                actions.put(toolCallAction.getName(), toolCallAction);

                FunctionTool tool =
                        FunctionTool.forResource(
                                "linkageErrorTool",
                                new JavaFunction(
                                        TestAgent.class, "linkageErrorTool", new Class<?>[0]),
                                Map.of());
                Map<String, ResourceProvider> tools = new HashMap<>();
                tools.put(
                        "linkageErrorTool",
                        JavaSerializableResourceProvider.createResourceProvider(
                                "linkageErrorTool", ResourceType.TOOL, tool));
                Map<ResourceType, Map<String, ResourceProvider>> resourceProviders =
                        new HashMap<>();
                resourceProviders.put(ResourceType.TOOL, tools);
                resourceProviders.put(
                        ResourceType.CHAT_MODEL,
                        Map.of(
                                "tool-model",
                                new JavaResourceProvider(
                                        "tool-model",
                                        ResourceType.CHAT_MODEL,
                                        ToolCallTestModel.withTools("linkageErrorTool"))));

                return new AgentPlan(actions, resourceProviders);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getBestEffortMemoryObservationPlan() {
            try {
                Action action =
                        new Action(
                                "bestEffortMemoryObservationAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "bestEffortMemoryObservationAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                return new AgentPlan(Map.of(action.getName(), action));
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getFailedActionAfterLtmAgentPlan() {
            try {
                Map<String, Action> actions = new LinkedHashMap<>();
                Action failingAction =
                        new Action(
                                "failingActionAfterLtm",
                                new JavaFunction(
                                        TestAgent.class,
                                        "failingActionAfterLtm",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                Action followingAction =
                        new Action(
                                "followingAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "followingAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                actions.put(failingAction.getName(), failingAction);
                actions.put(followingAction.getName(), followingAction);

                return new AgentPlan(actions);
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        // ==================== Actions for Exception Recovery Tests ====================

        /**
         * Action that uses durableExecute and does NOT catch the exception. This simulates the
         * behavior of built-in actions like ChatModelAction.
         */
        public static void durableExceptionUncaughtAction(Event event, RunnerContext context) {
            try {
                context.durableExecute(
                        durableCallable(
                                "uncaught-exception-action",
                                String.class,
                                () -> {
                                    UNCAUGHT_EXCEPTION_CALL_COUNTER.incrementAndGet();
                                    throw new IllegalStateException(
                                            "Simulated LLM failure: Connection timeout");
                                }));
            } catch (Exception e) {
                // Re-throw without wrapping - simulates built-in action behavior
                ExceptionUtils.rethrow(e);
            }
        }

        /**
         * Action that uses durableExecuteAsync and does NOT catch the exception. This simulates
         * async operations that fail.
         */
        public static void durableAsyncExceptionAction(Event event, RunnerContext context) {
            try {
                context.durableExecuteAsync(
                                durableCallable(
                                        "async-exception-action",
                                        String.class,
                                        () -> {
                                            ASYNC_EXCEPTION_CALL_COUNTER.incrementAndGet();
                                            throw new RuntimeException(
                                                    "Async operation failed: API error");
                                        }))
                        .await();
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
        }

        public static AgentPlan getDurableExceptionUncaughtAgentPlan() {
            try {
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                Map<String, Action> actions = new HashMap<>();

                Action exceptionAction =
                        new Action(
                                "durableExceptionUncaughtAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "durableExceptionUncaughtAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                actionsByEvent.put(
                        InputEvent.EVENT_TYPE, Collections.singletonList(exceptionAction));
                actions.put(exceptionAction.getName(), exceptionAction);

                return new AgentPlan(actions, new HashMap<>());
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }

        public static AgentPlan getDurableAsyncExceptionAgentPlan() {
            try {
                Map<String, List<Action>> actionsByEvent = new HashMap<>();
                Map<String, Action> actions = new HashMap<>();

                Action exceptionAction =
                        new Action(
                                "durableAsyncExceptionAction",
                                new JavaFunction(
                                        TestAgent.class,
                                        "durableAsyncExceptionAction",
                                        new Class<?>[] {Event.class, RunnerContext.class}),
                                Collections.singletonList(InputEvent.EVENT_TYPE));
                actionsByEvent.put(
                        InputEvent.EVENT_TYPE, Collections.singletonList(exceptionAction));
                actions.put(exceptionAction.getName(), exceptionAction);

                return new AgentPlan(actions, new HashMap<>());
            } catch (Exception e) {
                ExceptionUtils.rethrow(e);
            }
            return null;
        }
    }

    private static ActionState actionStateWithCallResults(CallResult... callResults) {
        ActionState actionState = new ActionState(null);
        for (CallResult callResult : callResults) {
            actionState.addCallResult(callResult);
        }
        return actionState;
    }

    private static void seedActionState(
            InMemoryActionStateStore actionStateStore,
            long key,
            long input,
            AgentPlan agentPlan,
            String actionName,
            ActionState actionState)
            throws Exception {
        InputEvent event = rootInputEventWithOccurrenceId(key, input);
        Action action = agentPlan.getActions().get(actionName);
        actionStateStore.put(key, 0L, action, event, actionState);
    }

    private static ActionState getStoredActionState(
            InMemoryActionStateStore actionStateStore,
            long key,
            long input,
            AgentPlan agentPlan,
            String actionName)
            throws Exception {
        InputEvent event = rootInputEventWithOccurrenceId(key, input);
        Action action = agentPlan.getActions().get(actionName);
        return actionStateStore.get(key, 0L, action, event);
    }

    /**
     * Builds an {@link InputEvent} carrying the same root occurrence identity the operator itself
     * assigns on the first (seqNum=0) event for this key, so a fixture's directly-seeded state keys
     * to the same durable-store key the operator computes when it processes its own {@code
     * InputEvent} for this key. Uses {@code LongSerializer} directly (the real keyed-state
     * backend's serializer for these {@code Long}-keyed harnesses, per {@link
     * #testDefaultStoreUsesKeyedStateBackendSerializer}) rather than the store's own encoder: the
     * operator now derives this identity independent of the store, and a store built standalone
     * with a generic serializer (as these fixtures' {@link InMemoryActionStateStore} instances are)
     * would otherwise compute a different, mismatched identity.
     */
    private static InputEvent rootInputEventWithOccurrenceId(long key, long input)
            throws Exception {
        InputEvent event = new InputEvent(input);
        event.setOccurrenceId(
                RuntimeIdentity.deriveRootEventOccurrenceId(
                        ActionStateUtil.generateBusinessKeyIdentity(key, LongSerializer.INSTANCE),
                        0L));
        return event;
    }

    /**
     * Records the ownership filter that {@code DurableExecutionManager.handleRecovery} installs on
     * the store during operator recovery, so tests can assert which key-groups a given subtask
     * would retain.
     */
    private static class FilterCapturingActionStateStore extends InMemoryActionStateStore {
        private volatile IntPredicate capturedOwnershipFilter;

        private FilterCapturingActionStateStore() {
            super(false);
        }

        @Override
        public void setOwnershipFilter(IntPredicate ownershipFilter) {
            this.capturedOwnershipFilter = ownershipFilter;
        }
    }

    private static class RecordingActionStateStore extends InMemoryActionStateStore {
        private final List<Long> prunedSeqNums = new java.util.ArrayList<>();

        private RecordingActionStateStore() {
            super(false);
        }

        @Override
        public void pruneState(Object key, long seqNum) {
            prunedSeqNums.add(seqNum);
        }

        private void clearPruneCalls() {
            prunedSeqNums.clear();
        }

        private List<Long> getPrunedSeqNums() {
            return prunedSeqNums;
        }
    }

    private static class SerializingActionStateStore extends InMemoryActionStateStore {
        private final Map<String, byte[]> completedStateBytes = new HashMap<>();

        private SerializingActionStateStore() {
            super(false);
        }

        @Override
        public void put(Object key, long seqNum, Action action, Event event, ActionState state)
                throws IOException {
            if (state.isCompleted()) {
                completedStateBytes.put(action.getName(), ActionStateSerde.serialize(state));
            }
            super.put(key, seqNum, action, event, state);
        }

        private Map<String, byte[]> getCompletedStateBytes() {
            return completedStateBytes;
        }
    }

    private enum FailingContextKey {
        INSTANCE;

        @Override
        public String toString() {
            throw new IllegalStateException("context key conversion failed");
        }
    }

    private static void assertMailboxSizeAndRun(TaskMailbox mailbox, int expectedSize)
            throws Exception {
        assertThat(mailbox.size()).isEqualTo(expectedSize);
        for (int i = 0; i < expectedSize; i++) {
            mailbox.take(TaskMailbox.MIN_PRIORITY).run();
        }
    }

    /**
     * Stand-in for a Java MCP server, built reflectively by a {@code JavaResourceProvider}. It has
     * no tools and no prompts, so only the operator's own lifecycle keeps it from leaking.
     */
    public static class RecordingMCPServer extends Resource {
        static final AtomicInteger LIST_TOOLS_CALLS = new AtomicInteger();
        static final AtomicInteger CLOSE_CALLS = new AtomicInteger();
        static volatile boolean unreachable;

        public RecordingMCPServer(ResourceDescriptor descriptor, ResourceContext context) {}

        public List<Resource> listTools() {
            LIST_TOOLS_CALLS.incrementAndGet();
            if (unreachable) {
                throw new IllegalStateException("connection refused");
            }
            return List.of();
        }

        public boolean supportsPrompts() {
            return false;
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.MCP_SERVER;
        }

        @Override
        public void close() {
            CLOSE_CALLS.incrementAndGet();
        }
    }

    private static AgentPlan planWithRecordingMCPServer() throws Exception {
        AgentPlan base = TestAgent.getAgentPlan(false);
        Map<String, ResourceProvider> servers = new HashMap<>();
        servers.put(
                "mcp",
                new JavaResourceProvider(
                        "mcp",
                        ResourceType.MCP_SERVER,
                        new ResourceDescriptor(
                                RecordingMCPServer.class.getName(), new HashMap<>())));
        Map<ResourceType, Map<String, ResourceProvider>> resourceProviders = new HashMap<>();
        resourceProviders.put(ResourceType.MCP_SERVER, servers);
        return new AgentPlan(base.getActions(), resourceProviders, base.getConfig());
    }

    @Test
    void testOpenDiscoversJavaMCPServerAndCloseReleasesIt() throws Exception {
        RecordingMCPServer.LIST_TOOLS_CALLS.set(0);
        RecordingMCPServer.CLOSE_CALLS.set(0);
        RecordingMCPServer.unreachable = false;
        AgentPlan plan = planWithRecordingMCPServer();

        // Building the plan must not have contacted the server.
        assertThat(RecordingMCPServer.LIST_TOOLS_CALLS.get()).isZero();

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            testHarness.open();

            assertThat(RecordingMCPServer.LIST_TOOLS_CALLS.get()).isEqualTo(1);
            assertThat(RecordingMCPServer.CLOSE_CALLS.get()).isZero();
        }

        // The server found nothing to register, yet closing the operator still closes it.
        assertThat(RecordingMCPServer.CLOSE_CALLS.get()).isEqualTo(1);
    }

    @Test
    void testOpenFailsWhenJavaMCPServerIsUnreachable() throws Exception {
        RecordingMCPServer.LIST_TOOLS_CALLS.set(0);
        RecordingMCPServer.CLOSE_CALLS.set(0);
        RecordingMCPServer.unreachable = true;
        AgentPlan plan = planWithRecordingMCPServer();

        try (KeyedOneInputStreamOperatorTestHarness<Long, Long, Object> testHarness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory(plan, true),
                        (KeySelector<Long, Long>) value -> value,
                        TypeInformation.of(Long.class))) {
            assertThatThrownBy(testHarness::open)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("MCP server 'mcp'")
                    .hasRootCauseMessage("connection refused");
        } finally {
            RecordingMCPServer.unreachable = false;
        }
    }
}
