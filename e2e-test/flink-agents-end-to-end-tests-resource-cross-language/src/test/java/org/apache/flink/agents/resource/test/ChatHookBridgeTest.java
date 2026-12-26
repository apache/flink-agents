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

package org.apache.flink.agents.resource.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.hooks.CallRejectedException;
import org.apache.flink.agents.api.hooks.ChatCallArguments;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.ChatHookPoint;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.hooks.HookTarget;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.plan.hooks.Hook;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.python.utils.PythonResourceAdapterImpl;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

public class ChatHookBridgeTest {
    private static final String MODULE = "flink_agents.runtime.tests.chat_hook_bridge";

    public static ChatHookContext before(ChatHookContext context) {
        ChatCallRequest request = context.getRequest();
        assertThat(request.getModelName()).isEqualTo("fixture");
        ChatCallArguments args = request.getArguments();
        String text = args.getMessages().get(0).getText() + "-java";
        return context.replaceArguments(
                args.toBuilder().setMessages(List.of(ChatMessage.user(text))).build());
    }

    public static ChatHookContext after(ChatHookContext context) {
        return context.setResult(
                new ChatResult(
                        new ChatMessage(
                                MessageRole.ASSISTANT,
                                context.getResult().getText() + "-java-post"),
                        null,
                        null,
                        null,
                        null,
                        Map.of("source", "java")));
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
                new org.apache.flink.agents.api.hooks.Hook(
                        org.apache.flink.agents.api.function.PythonFunction.of(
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
            interpreter.exec("from flink_agents.runtime.tests import chat_hook_bridge");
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

    private static PythonInterpreterConfig interpreterConfig() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agents"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        return PythonInterpreterConfig.newBuilder()
                .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                .addPythonPaths(root.resolve("python").toString())
                .build();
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
                                            "from flink_agents.runtime.tests import"
                                                    + " chat_hook_bridge");
                                    return worker;
                                });
                ResourceCache cache = new ResourceCache(Map.of())) {
            manager.exec("from flink_agents.runtime import python_java_utils");
            manager.exec("from flink_agents.runtime.tests import chat_hook_bridge");
            ResourceContext resources = cache.getResourceContext();
            JavaResourceAdapter javaAdapter =
                    new JavaResourceAdapter(resources, getClass().getClassLoader());
            PythonResourceAdapterImpl pythonAdapter =
                    new PythonResourceAdapterImpl(resources, manager, javaAdapter);
            List<Tool> expectedTools = List.of(mock(Tool.class));
            OutputSchema schema = new OutputSchema(new RowTypeInfo(Types.STRING));
            BaseChatModelSetup model =
                    new BaseChatModelSetup(
                            new ResourceDescriptor("fixture", Map.of("connection", "server")),
                            resources) {
                        @Override
                        public Map<String, Object> getParameters() {
                            return Map.of();
                        }

                        @Override
                        public ChatResult chat(
                                List<ChatMessage> messages,
                                Map<String, Object> args,
                                Map<String, Object> params) {
                            return new ChatResult(
                                    new ChatMessage(
                                            MessageRole.ASSISTANT, messages.get(0).getText()));
                        }

                        @Override
                        public ChatResult chat(
                                List<ChatMessage> messages,
                                List<Tool> explicitTools,
                                Map<String, Object> params,
                                Object outputSchema) {
                            assertThat(explicitTools).isSameAs(expectedTools);
                            assertThat(outputSchema).isSameAs(schema);
                            return chat(messages, Map.of(), params);
                        }
                    };
            UnaryOperator<ChatHookContext> pre = pythonHook("before", pythonAdapter);
            UnaryOperator<ChatHookContext> post = pythonHook("after", pythonAdapter);
            HookedChatModelSetup view =
                    new HookedChatModelSetup(model, List.of(pre), List.of(post));

            Callable<Void> check =
                    () -> {
                        ChatResult result =
                                view.chat(
                                        List.of(new ChatMessage(MessageRole.USER, "hello")),
                                        Map.of(),
                                        Map.of());
                        assertThat(result.getText()).isEqualTo("hello-python-python-post");
                        assertThat(result.getMetadata()).containsEntry("source", "python");
                        assertThat(
                                        view.chat(
                                                        List.of(ChatMessage.user("prepared")),
                                                        expectedTools,
                                                        Map.of(),
                                                        schema)
                                                .getText())
                                .isEqualTo("prepared-python-python-post");
                        HookedChatModelSetup postOnly =
                                new HookedChatModelSetup(model, List.of(), List.of(post));
                        ChatResult decimalResult =
                                postOnly.chat(
                                        List.of(ChatMessage.user("decimal")),
                                        Map.of(),
                                        Map.of("temperature", new BigDecimal("0.25")));
                        assertThat(decimalResult.getText()).isEqualTo("decimal-python-post");
                        Map<String, Object> pythonResult =
                                (Map<String, Object>)
                                        manager.invoke(
                                                "chat_hook_bridge.run_java_hooks", javaAdapter);
                        assertThat(pythonResult)
                                .containsEntry("text", "hello-java-java-post")
                                .containsEntry("calls", 1L);
                        checkContextRoundtrip(pythonAdapter);
                        checkFailures(model, pythonAdapter);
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

    private void checkContextRoundtrip(PythonResourceAdapterImpl pythonAdapter) {
        ChatMessage message =
                new ChatMessage(
                        MessageRole.USER, List.of(ImageBlock.fromBase64("image/png", "aGVsbG8=")));
        ChatCallArguments args =
                ChatCallArguments.builder(List.of(message))
                        .setModelParam("temperature", 0.25)
                        .build();
        ChatCallRequest rich = ChatCallRequest.of("model", args);
        ChatHookContext copied =
                pythonHook("unchanged", pythonAdapter)
                        .apply(new HookedChatModelSetup.Context(rich, null, null));
        assertThat(copied.getRequest().getModelName()).isEqualTo("model");
        assertThat(copied.getRequest().getArguments()).usingRecursiveComparison().isEqualTo(args);
    }

    private static UnaryOperator<ChatHookContext> pythonHook(
            String name, PythonResourceAdapterImpl adapter) {
        Hook hook = new Hook(new PythonFunction(MODULE, name));
        hook.setPythonResourceAdapter(adapter);
        hook.validateForChat();
        return hook.forChat();
    }

    private void checkFailures(BaseChatModelSetup model, PythonResourceAdapterImpl pythonAdapter) {
        Map<String, Class<? extends Throwable>> failures =
                Map.of(
                        "reject", CallRejectedException.class,
                        "broken", HookExecutionException.class,
                        "framework_fault", UncapturableException.class,
                        "cancelled", CancellationException.class);
        for (Map.Entry<String, Class<? extends Throwable>> failure : failures.entrySet()) {
            String hook = failure.getKey();
            HookedChatModelSetup failing =
                    new HookedChatModelSetup(
                            model, List.of(pythonHook(hook, pythonAdapter)), List.of());
            assertThatThrownBy(() -> failing.chat(List.of(), Map.of(), Map.of()))
                    .as("Python hook: %s", hook)
                    .isInstanceOf(failure.getValue());
        }

        UnaryOperator<ChatHookContext> post = pythonHook("copy_context", pythonAdapter);
        HookedChatModelSetup invalidPost =
                new HookedChatModelSetup(model, List.of(), List.of(post));
        List<ChatMessage> messages = List.of(new ChatMessage(MessageRole.USER, "hello"));
        assertThatThrownBy(() -> invalidPost.chat(messages, Map.of(), Map.of()))
                .isInstanceOf(HookExecutionException.class)
                .hasStackTraceContaining("A chat hook must return the supplied context");
    }
}
