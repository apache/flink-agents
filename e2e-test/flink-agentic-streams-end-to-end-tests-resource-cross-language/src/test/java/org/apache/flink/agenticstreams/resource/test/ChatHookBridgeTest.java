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

package org.apache.flink.agenticstreams.resource.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.agents.OutputSchema;
import org.apache.flink.agenticstreams.api.agents.ReActLoopBudget;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.TestingChatSetup;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.DurableFuture;
import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.hooks.CallRejectedException;
import org.apache.flink.agenticstreams.api.hooks.ChatCallArguments;
import org.apache.flink.agenticstreams.api.hooks.ChatCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.HookExecutionException;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.PythonOutputSchema;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.plan.actions.ChatModelAction;
import org.apache.flink.agenticstreams.plan.actions.ChatModelInvoker;
import org.apache.flink.agenticstreams.plan.chat.HookedChatModelSetup;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain.NamedHook;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agenticstreams.runtime.actionstate.CallResult;
import org.apache.flink.agenticstreams.runtime.async.AsyncExecutorThreadFactory;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonResourceAdapterImpl;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;
import pemja.core.object.PyObject;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ChatHookBridgeTest {
    private static final String MODULE = "flink_agentic_streams.runtime.tests.chat_hook_bridge";

    public static ChatHookContext before(ChatHookContext context) {
        ChatCallRequest request = context.getRequest();
        assertThat(request.getSetupName()).isEqualTo("setup");
        assertThat(request.areToolsAllowed()).isTrue();
        assertThat(request.getOutputSchema()).isInstanceOf(PythonOutputSchema.class);
        ChatCallArguments args = request.getArguments();
        assertThat(args.getModelName()).isEqualTo("fixture");
        assertThat(args.getToolNames()).containsExactly("first");
        context.replaceArguments(
                args.toBuilder()
                        .setMessages(
                                List.of(
                                        ChatMessage.user(
                                                args.getMessages().get(0).getText() + "-java")))
                        .setModelName("fast")
                        .build());
        assertThat(context.tryReplaceToolNames(List.of("second"))).isTrue();
        return context;
    }

    public static ChatHookContext describeSchema(ChatHookContext context) {
        PythonOutputSchema schema = (PythonOutputSchema) context.getRequest().getOutputSchema();
        return context.setResultMessage(
                ChatMessage.assistant(schema == null ? "absent" : schema.getDescription()));
    }

    public static ChatHookContext unchanged(ChatHookContext context) {
        return context;
    }

    public static ChatHookContext after(ChatHookContext context) {
        ChatResult result = context.getResult();
        assertThat(context.getRequest().getArguments().getModelName()).isEqualTo("fast");
        assertThat(context.getRequest().getOutputSchema()).isInstanceOf(PythonOutputSchema.class);
        assertThat(result.getResponseId()).isEqualTo("id");
        result.getMetadata().clear();
        return context.setResultMessage(ChatMessage.assistant(result.getText() + "-java-post"));
    }

    public static void unexpectedAction(Event event, RunnerContext ctx) {
        throw new AssertionError("Action must not run before hook validation");
    }

    @Test
    @Timeout(60)
    void invalidPythonPostHookFailsAtOperatorStartup() throws Exception {
        Agent agent = new Agent();
        agent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                getClass().getMethod("unexpectedAction", Event.class, RunnerContext.class));
        agent.addResource(
                "model", ResourceType.CHAT_MODEL, new ResourceDescriptor("fixture", Map.of()));
        agent.addResource(
                "audit",
                ResourceType.HOOK,
                new org.apache.flink.agenticstreams.api.hooks.Hook(
                        org.apache.flink.agenticstreams.api.function.PythonFunction.of(
                                MODULE, "tool_post")));
        agent.addHooks(
                HookTarget.chatModels(List.of("model")), ChatHookPoint.POST_CHAT, List.of("audit"));

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        AgentsExecutionEnvironment agents = AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agents.fromDataStream(env.fromData("ok"), value -> value)
                .apply(agent)
                .toDataStream()
                .print();
        assertThatThrownBy(agents::execute)
                .hasStackTraceContaining("Invalid chat model hook 'audit'")
                .hasStackTraceContaining("Incompatible context type for chat hook tool_post");
    }

    @Test
    void missingJavaPostHookFailsBeforeModelLookup() throws Exception {
        try (PythonInterpreter interpreter = new PythonInterpreter(interpreterConfig())) {
            interpreter.exec("from flink_agentic_streams.runtime.tests import chat_hook_bridge");
            String json =
                    (String)
                            interpreter.invoke(
                                    "chat_hook_bridge.invalid_java_hook_plan",
                                    getClass().getName());
            AgentPlan plan = new ObjectMapper().readValue(json, AgentPlan.class);
            try (ResourceCache cache =
                    new ResourceCache(
                            plan.getResourceProviders(),
                            plan.getHookBindings(),
                            getClass().getClassLoader(),
                            () -> null,
                            plan.getConfig())) {
                assertThatThrownBy(cache::validateHookBindings)
                        .hasMessageContaining("Invalid chat model hook 'audit'")
                        .hasRootCauseInstanceOf(NoSuchMethodException.class);
                assertThat(cache.materializedResources(ResourceType.CHAT_MODEL)).isEmpty();
            }
        }
    }

    @Test
    void pythonRetryRecoversBeforeNativeConversion() throws Exception {
        try (PythonInterpreter interpreter = new PythonInterpreter(interpreterConfig())) {
            interpreter.exec("from flink_agentic_streams.runtime.tests import chat_hook_bridge");
            ChatRequestEvent event =
                    new ChatRequestEvent("model", List.of(ChatMessage.user("hello")))
                            .withBudget(ReActLoopBudget.builder().maxTokens(20L).build());
            long uninterrupted = runPythonRetry(interpreter, new ActionState(event), null);
            assertThat(uninterrupted).isEqualTo(11L);

            AtomicReference<byte[]> persisted = new AtomicReference<>();
            assertThatThrownBy(() -> runPythonRetry(interpreter, new ActionState(event), persisted))
                    .hasMessageContaining("interrupt before native conversion");
            ActionState restored = ActionStateSerde.deserialize(persisted.get());
            assertThat(restored.getCallResults())
                    .extracting(CallResult::getFunctionId)
                    .containsExactly("chat:pre", "chat", "chat:pre", "chat");
            assertThat(runPythonRetry(interpreter, restored, null)).isEqualTo(uninterrupted);
        }
    }

    private static long runPythonRetry(
            PythonInterpreter interpreter, ActionState journal, AtomicReference<byte[]> interrupt)
            throws Exception {
        RunnerContextImpl runner =
                new RunnerContextImpl(
                        null,
                        () -> {},
                        new AgentPlan(new Agent()),
                        null,
                        "test",
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        runner.setDurableExecutionContext(
                new RunnerContextImpl.DurableExecutionContext(
                        "key",
                        1L,
                        ChatModelAction.getChatModelAction(),
                        journal.getTaskEvent(),
                        journal,
                        (key, seq, action, event, saved) -> {
                            // Both attempts record a pre-hook call and a model call.
                            if (interrupt != null && saved.getCallResultCount() == 4) {
                                interrupt.set(ActionStateSerde.serialize(saved));
                                throw new IllegalStateException(
                                        "interrupt before native conversion");
                            }
                        }));
        return (long)
                interpreter.invoke(
                        "chat_hook_bridge.retry_with_native_conversion",
                        runner,
                        new ObjectMapper().writeValueAsString(journal.getTaskEvent()),
                        journal.getCallResultCount() > 0);
    }

    private static PythonInterpreterConfig interpreterConfig() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agentic_streams"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        return PythonInterpreterConfig.newBuilder()
                .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                .addPythonPaths(root.resolve("python").toString())
                .build();
    }

    private static Tool tool(String name, String description) {
        Tool tool = mock(Tool.class);
        when(tool.getName()).thenReturn(name);
        when(tool.getDescription()).thenReturn(description);
        return tool;
    }

    public static final class JavaSetup extends TestingChatSetup {
        JavaSetup(ResourceContext resources) {
            super(new ResourceDescriptor("fixture", Map.of("connection", "c")), resources);
            model = "fixture";
            skillDiscoveryPrompt = "Available skills";
            toolNames.addAll(List.of("lookup", Skills.LOAD_SKILL_TOOL));
            tools.add(tool("lookup", "root"));
            tools.add(tool(Skills.LOAD_SKILL_TOOL, "skills"));
        }

        @Override
        public ChatResult chat(ChatRequest request) {
            List<ChatMessage> messages = request.getMessages();
            List<Tool> selected = request.getTools();
            Map<String, Object> params = request.getModelParams();
            return describeTools(messages, selected, params);
        }
    }

    public static final class JavaConnection extends BaseChatModelConnection {
        JavaConnection(ResourceContext resources) {
            super(new ResourceDescriptor("fixture", Map.of()), resources);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, List<Tool> tools, Map<String, Object> params) {
            return describeTools(messages, tools, params);
        }
    }

    private static ChatResult describeTools(
            List<ChatMessage> messages, List<Tool> selected, Map<String, Object> params) {
        assertThat(params).containsEntry("model", "fast");
        String text = messages.stream().map(ChatMessage::getText).collect(Collectors.joining("-"));
        for (Tool tool : selected) {
            text += "-" + tool.getDescription();
        }
        return new ChatResult(ChatMessage.assistant(text));
    }

    private static ResourceProvider coldTool(String name) throws Exception {
        Thread owner = Thread.currentThread();
        ResourceProvider provider = mock(ResourceProvider.class);
        when(provider.provide(any(), any()))
                .thenAnswer(
                        call -> {
                            assertThat(Thread.currentThread()).isSameAs(owner);
                            return tool(name, name);
                        });
        return provider;
    }

    @ParameterizedTest(name = "worker thread: {0}, Java connection: {1}")
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    @Timeout(60)
    void inheritedSetupsResolveSelectedToolsInTheCallingScope(
            boolean useWorker, boolean javaConnection) throws Exception {
        PythonInterpreterConfig config = interpreterConfig();
        AgentPlan plan = new AgentPlan(new Agent());
        Map<String, ResourceProvider> tools =
                Map.of("from_python", coldTool("from_python"), "from_java", coldTool("from_java"));
        try (PythonInterpreterManager manager =
                        new PythonInterpreterManager(
                                new PythonInterpreter(config),
                                () -> new PythonInterpreter(config));
                ResourceCache root = new ResourceCache(Map.of());
                PythonResourceScope scope = new PythonResourceScope(manager, plan, root);
                ResourceCache child =
                        new ResourceCache(
                                Map.of(ResourceType.TOOL, tools),
                                List.of(),
                                getClass().getClassLoader(),
                                root,
                                "child")) {
            child.initializeResourceScope(new ObjectMapper().writeValueAsString(plan));
            root.put("lookup", ResourceType.TOOL, tool("lookup", "root"));
            root.put(
                    Skills.LOAD_SKILL_TOOL,
                    ResourceType.TOOL,
                    tool(Skills.LOAD_SKILL_TOOL, "skills"));
            root.put("shared", ResourceType.TOOL, tool("shared", "shared"));
            child.put("lookup", ResourceType.TOOL, tool("lookup", "child"));
            manager.exec("from flink_agentic_streams.runtime.tests import chat_hook_bridge");
            PyObject runner = scope.executor.getPythonRunnerContext();
            PythonChatModelSetup setup =
                    new PythonChatModelSetup(
                            scope.adapter,
                            (PyObject)
                                    manager.invoke(
                                            "chat_hook_bridge.python_setup",
                                            runner,
                                            javaConnection
                                                    ? new JavaConnection(root.getResourceContext())
                                                    : null),
                            new ResourceDescriptor("fixture", Map.of("connection", "c")),
                            root.getResourceContext());
            root.put("model", ResourceType.CHAT_MODEL, setup);
            assertThat(
                            manager.invoke(
                                    "chat_hook_bridge.call_from_python",
                                    javaConnection
                                            ? null
                                            : new JavaSetup(root.getResourceContext()),
                                    runner,
                                    useWorker))
                    .isEqualTo("hello-child-from_python-shared");
            AsyncExecutorThreadFactory workers =
                    new AsyncExecutorThreadFactory(manager::releaseCurrentThreadInterpreter);
            Executor executor = useWorker ? task -> workers.newThread(task).start() : Runnable::run;
            try {
                assertThat(
                                callPythonSetup(
                                        child,
                                        List.of("lookup", "from_java", "shared"),
                                        executor,
                                        useWorker))
                        .isEqualTo("hello-child-from_java-shared");
            } finally {
                workers.awaitThreadExit();
            }
            // A Java connection receives metadata from the Python setup, not Java tool instances.
            verify(tools.get("from_java"), never()).provide(any(), any());
            if (javaConnection) {
                verify(tools.get("from_python"), never()).provide(any(), any());
            }
            assertThat(callPythonSetup(root, List.of("lookup"), Runnable::run, false))
                    .isEqualTo("hello-root");
        }
    }

    private static String callPythonSetup(
            ResourceCache cache, List<String> names, Executor executor, boolean async)
            throws Exception {
        RunnerContextImpl ctx = mock(RunnerContextImpl.class);
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.CHAT_ASYNC, async);
        when(ctx.getConfig()).thenReturn(config);
        when(ctx.getSensoryMemory()).thenReturn(mock(MemoryObject.class));
        when(ctx.durableExecute(any()))
                .thenAnswer(call -> ((DurableCallable<?>) call.getArgument(0)).call());
        when(ctx.durableExecuteAsync(any()))
                .thenAnswer(call -> runAsync(call.getArgument(0), executor));
        when(ctx.durableExecuteAsync(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            Callable<DurableCallable<?>> prepare = call.getArgument(2);
                            return runAsync(prepare.call(), executor);
                        });
        UnaryOperator<ChatHookContext> select =
                c -> {
                    ChatCallArguments args = c.getRequest().getArguments();
                    assertThat(args.getMessages())
                            .extracting(ChatMessage::getText)
                            .containsExactly("hello");
                    assertThat(args.getToolNames())
                            .containsExactly("lookup", Skills.LOAD_SKILL_TOOL);
                    return c.replaceArguments(
                            args.toBuilder().setToolNames(names).setModelName("fast").build());
                };
        HookedChatModelSetup model =
                new HookedChatModelSetup(
                        "model",
                        (BaseChatModelSetup) cache.getResource("model", ResourceType.CHAT_MODEL),
                        new ChatHookChain(List.of(new NamedHook("select", select)), List.of()),
                        cache.getChatToolResolver());
        when(ctx.getResource("model", ResourceType.CHAT_MODEL)).thenReturn(model);
        String response =
                ChatModelInvoker.chatWithRetries(
                                UUID.randomUUID(),
                                "model",
                                "chat",
                                List.of(ChatMessage.user("hello")),
                                Map.of(),
                                null,
                                ctx,
                                0,
                                0L)
                        .response
                        .getText();
        // Quality checks resolve a foreign setup's tool metadata in the caller's scope.
        Tool lookup = (Tool) cache.getResource("lookup", ResourceType.TOOL);
        assertThat(model.resolveSelectedTools(List.of("lookup"))).containsExactly(lookup);
        assertThat(
                        model.chat(
                                        ChatRequest.builder()
                                                .messages(List.of(ChatMessage.user("hello")))
                                                .schemaInstruction("schema")
                                                .build())
                                .getText())
                .isEqualTo("schema-" + response);
        return response;
    }

    private static DurableFuture<?> runAsync(DurableCallable<?> call, Executor executor)
            throws Exception {
        DurableFuture<?> future = mock(DurableFuture.class);
        when(future.await())
                .thenAnswer(
                        ignored -> {
                            FutureTask<?> task = new FutureTask<>(call::call);
                            executor.execute(task);
                            return task.get();
                        });
        return future;
    }

    @ParameterizedTest(name = "worker thread: {0}")
    @ValueSource(booleans = {false, true})
    void runsBothDirectionsOnOwnerAndWorkerThreads(boolean useWorker) throws Exception {
        PythonInterpreterConfig config = interpreterConfig();
        PythonInterpreter interpreter = new PythonInterpreter(config);
        try (PythonInterpreterManager manager =
                        new PythonInterpreterManager(
                                interpreter,
                                () -> {
                                    PythonInterpreter worker = new PythonInterpreter(config);
                                    worker.exec(
                                            "from flink_agentic_streams.runtime.tests import"
                                                    + " chat_hook_bridge");
                                    return worker;
                                });
                ResourceCache cache = new ResourceCache(Map.of())) {
            manager.exec("from flink_agentic_streams.runtime import python_java_utils");
            manager.exec("from flink_agentic_streams.runtime.tests import chat_hook_bridge");
            ResourceContext resources = cache.getResourceContext();
            JavaResourceAdapter javaAdapter =
                    new JavaResourceAdapter(resources, getClass().getClassLoader());
            PythonResourceAdapterImpl pythonAdapter = new PythonResourceAdapterImpl(null, manager);
            ChatHookChain chain =
                    new ChatHookChain(
                            List.of(pythonHook("before", pythonAdapter)),
                            List.of(pythonHook("after", pythonAdapter)));
            Callable<Void> check =
                    () -> {
                        ChatCallArguments args =
                                ChatCallArguments.builder(List.of(ChatMessage.user("hello")))
                                        .setModelName("fixture")
                                        .setModelParam("temperature", new BigDecimal("0.25"))
                                        .setToolNames(List.of("first"))
                                        .build();
                        ChatCallRequest request =
                                ChatCallRequest.of("setup", args, ChatMessage.class, true);
                        ChatCallRequest updated = chain.runPre(request).getRequest();
                        assertThat(updated.getOutputSchema()).isSameAs(ChatMessage.class);
                        assertThat(updated.getArguments().getModelName()).isEqualTo("fast");
                        assertThat(updated.getArguments().getModelParams())
                                .containsEntry("temperature", new BigDecimal("0.25"));
                        assertThat(updated.getArguments().getToolNames()).containsExactly("second");
                        ChatResult result =
                                chain.runPost(
                                        updated,
                                        new ChatResult(
                                                ChatMessage.assistant(
                                                        updated.getArguments()
                                                                .getMessages()
                                                                .get(0)
                                                                .getText()),
                                                "fast",
                                                "id",
                                                null,
                                                "stop",
                                                Map.of("source", "provider")));
                        assertThat(result.getText()).isEqualTo("hello-python-python-post");
                        assertThat(result.getMetadata()).containsEntry("source", "provider");
                        assertThat(result.getResponseId()).isEqualTo("id");
                        assertThat(result.getFinishReason()).isEqualTo("stop");
                        ChatHookChain readOnly =
                                new ChatHookChain(
                                        List.of(), List.of(pythonHook("unchanged", pythonAdapter)));
                        ChatHookContext pre = readOnly.runPre(request);
                        assertThat(readOnly.runPost(pre.getRequest(), result)).isSameAs(result);
                        checkSchemaDescriptions(pythonAdapter, request);
                        Map<String, Object> pythonResult =
                                (Map<String, Object>)
                                        manager.invoke(
                                                "chat_hook_bridge.run_java_hooks", javaAdapter);
                        assertThat(pythonResult)
                                .containsEntry("text", "hello-java-java-post")
                                .containsEntry("response_id", "id");
                        checkContextRoundtrip(pythonAdapter);
                        checkFailures(pythonAdapter);
                        return null;
                    };
            if (useWorker) {
                CompletableFuture.runAsync(
                                () -> {
                                    try {
                                        check.call();
                                    } catch (Exception e) {
                                        throw new RuntimeException(e);
                                    }
                                })
                        .get();
            } else {
                check.call();
            }
        }
    }

    private void checkSchemaDescriptions(
            PythonResourceAdapterImpl adapter, ChatCallRequest request) {
        ChatHookChain chain =
                new ChatHookChain(List.of(pythonHook("describe_schema", adapter)), List.of());
        assertThat(chain.runPre(request).getResult().getText())
                .isEqualTo(ChatMessage.class.getName());
        RowTypeInfo row =
                new RowTypeInfo(new TypeInformation<?>[] {Types.STRING}, new String[] {"value"});
        ChatCallArguments args = request.getArguments();
        ChatCallRequest withRow = ChatCallRequest.of("setup", args, new OutputSchema(row), true);
        assertThat(chain.runPre(withRow).getResult().getText()).isEqualTo(row.toString());
        ChatCallRequest withoutSchema = ChatCallRequest.of("setup", args, null, true);
        assertThat(chain.runPre(withoutSchema).getResult().getText()).isEqualTo("absent");
    }

    private void checkContextRoundtrip(PythonResourceAdapterImpl pythonAdapter) {
        ChatMessage message =
                new ChatMessage(
                        MessageRole.USER, List.of(ImageBlock.fromBase64("image/png", "aGVsbG8=")));
        ChatCallArguments args =
                ChatCallArguments.builder(List.of(message))
                        .setModelParam("temperature", 0.25)
                        .build();
        ChatCallRequest rich = ChatCallRequest.of("model", args, null, false);
        ChatHookContext copied =
                pythonHook("unchanged", pythonAdapter).apply(new ChatHookChain.Context(rich, null));
        assertThat(copied.getRequest().getSetupName()).isEqualTo("model");
        assertThat(copied.getRequest().areToolsAllowed()).isFalse();
        assertThat(copied.getRequest().getArguments()).usingRecursiveComparison().isEqualTo(args);
    }

    private static NamedHook pythonHook(String name, PythonResourceAdapterImpl adapter) {
        Hook hook = new Hook(new PythonFunction(MODULE, name));
        hook.setPythonResourceAdapter(adapter);
        hook.validateForChat();
        return new NamedHook(name, hook.forChat());
    }

    private void checkFailures(PythonResourceAdapterImpl pythonAdapter) {
        ChatCallRequest request =
                ChatCallRequest.of("m", ChatCallArguments.builder(List.of()).build(), null, true);
        Map<String, Class<? extends Throwable>> failures =
                Map.of(
                        "reject", CallRejectedException.class,
                        "broken", HookExecutionException.class,
                        "framework_fault", UncapturableException.class,
                        "cancelled", CancellationException.class);
        for (Map.Entry<String, Class<? extends Throwable>> failure : failures.entrySet()) {
            String hook = failure.getKey();
            ChatHookChain failing =
                    new ChatHookChain(List.of(pythonHook(hook, pythonAdapter)), List.of());
            assertThatThrownBy(() -> failing.runPre(request))
                    .as("Python hook: %s", hook)
                    .isInstanceOf(failure.getValue());
        }

        NamedHook post = pythonHook("copy_context", pythonAdapter);
        ChatHookChain invalidPost = new ChatHookChain(List.of(), List.of(post));
        assertThatThrownBy(
                        () ->
                                invalidPost.runPost(
                                        request, new ChatResult(ChatMessage.assistant("answer"))))
                .isInstanceOf(HookExecutionException.class)
                .hasStackTraceContaining("A chat hook must return the supplied context");
    }
}
