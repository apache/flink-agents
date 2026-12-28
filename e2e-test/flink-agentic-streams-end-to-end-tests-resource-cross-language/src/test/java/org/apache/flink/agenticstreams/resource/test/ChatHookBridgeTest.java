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
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.hooks.CallRejectedException;
import org.apache.flink.agenticstreams.api.hooks.ChatCallArguments;
import org.apache.flink.agenticstreams.api.hooks.ChatCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.HookExecutionException;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.plan.chat.ChatHookChain;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonResourceAdapterImpl;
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

public class ChatHookBridgeTest {
    private static final String MODULE = "flink_agentic_streams.runtime.tests.chat_hook_bridge";

    public static ChatHookContext before(ChatHookContext context) {
        ChatCallRequest request = context.getRequest();
        assertThat(request.getSetupName()).isEqualTo("setup");
        assertThat(request.areToolsAllowed()).isTrue();
        ChatCallArguments args = request.getArguments();
        assertThat(args.getModelName()).isEqualTo("fixture");
        assertThat(args.getToolNames()).containsExactly("first");
        return context.replaceArguments(
                args.toBuilder()
                        .setMessages(
                                List.of(
                                        ChatMessage.user(
                                                args.getMessages().get(0).getText() + "-java")))
                        .setModelName("fast")
                        .setToolNames(List.of("second"))
                        .build());
    }

    public static ChatHookContext unchanged(ChatHookContext context) {
        return context;
    }

    public static ChatHookContext after(ChatHookContext context) {
        ChatResult result = context.getResult();
        assertThat(context.getRequest().getArguments().getModelName()).isEqualTo("fast");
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
                        ChatCallRequest request = ChatCallRequest.of("setup", args, null, true);
                        ChatCallRequest updated = chain.runPre(request).getRequest();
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
                        assertThatThrownBy(
                                        () ->
                                                chain.runPre(
                                                        ChatCallRequest.of(
                                                                "setup", args, String.class, true)))
                                .isInstanceOf(HookExecutionException.class)
                                .hasStackTraceContaining("output schemas");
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

    private static UnaryOperator<ChatHookContext> pythonHook(
            String name, PythonResourceAdapterImpl adapter) {
        Hook hook = new Hook(new PythonFunction(MODULE, name));
        hook.setPythonResourceAdapter(adapter);
        hook.validateForChat();
        return hook.forChat();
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

        UnaryOperator<ChatHookContext> post = pythonHook("copy_context", pythonAdapter);
        ChatHookChain invalidPost = new ChatHookChain(List.of(), List.of(post));
        assertThatThrownBy(
                        () ->
                                invalidPost.runPost(
                                        request, new ChatResult(ChatMessage.assistant("answer"))))
                .isInstanceOf(HookExecutionException.class)
                .hasStackTraceContaining("A chat hook must return the supplied context");
    }
}
