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

import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.function.PythonFunction;
import org.apache.flink.agents.api.hooks.CallRejectedException;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.runtime.ChatHookInvoker;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.python.utils.PythonResourceAdapterImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;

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
    private static final String MODULE = "flink_agents.runtime.tests.chat_hook_bridge";

    public static ChatHookContext before(ChatHookContext context) {
        ChatCallRequest request = context.getRequest();
        return context.withRequest(
                new ChatCallRequest(
                        request.getModelName(),
                        List.of(
                                new ChatMessage(
                                        MessageRole.USER,
                                        request.getMessages().get(0).getText() + "-java")),
                        request.getPromptArgs(),
                        request.getModelParams(),
                        request.getTools(),
                        request.getOutputSchema()));
    }

    public static ChatHookContext after(ChatHookContext context) {
        return context.withResult(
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

    @ParameterizedTest(name = "worker thread: {0}")
    @ValueSource(booleans = {false, true})
    void runsBothDirectionsOnOwnerAndWorkerThreads(boolean useWorker) throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agents"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        PythonInterpreterConfig config =
                PythonInterpreterConfig.newBuilder()
                        .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                        .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                        .addPythonPaths(root.resolve("python").toString())
                        .build();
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
            BaseChatModelSetup model =
                    new BaseChatModelSetup(new ResourceDescriptor("fixture", Map.of()), resources) {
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
                    };
            UnaryOperator<ChatHookContext> pre =
                    ChatHookInvoker.resolve(
                            new Hook(PythonFunction.of(MODULE, "before")),
                            getClass().getClassLoader(),
                            pythonAdapter,
                            resources);
            UnaryOperator<ChatHookContext> post =
                    ChatHookInvoker.resolve(
                            new Hook(PythonFunction.of(MODULE, "after")),
                            getClass().getClassLoader(),
                            pythonAdapter,
                            resources);
            HookedChatModelSetup view =
                    new HookedChatModelSetup("model", model, List.of(pre), List.of(post));

            Callable<Void> check =
                    () -> {
                        ChatResult result =
                                view.chat(
                                        List.of(new ChatMessage(MessageRole.USER, "hello")),
                                        Map.of(),
                                        Map.of());
                        assertThat(result.getText()).isEqualTo("hello-python-python-post");
                        assertThat(result.getMetadata()).containsEntry("source", "python");
                        Map<String, Object> pythonResult =
                                (Map<String, Object>)
                                        manager.invoke(
                                                "chat_hook_bridge.run_java_hooks", javaAdapter);
                        assertThat(pythonResult)
                                .containsEntry("text", "hello-java-java-post")
                                .containsEntry("calls", 1L);
                        checkContextRoundtrip(pythonAdapter, resources);
                        checkFailures(model, pythonAdapter, resources);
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

    private void checkContextRoundtrip(
            PythonResourceAdapterImpl pythonAdapter, ResourceContext resources) throws Exception {
        ChatCallRequest rich =
                new ChatCallRequest(
                        "model",
                        List.of(
                                new ChatMessage(
                                        MessageRole.USER,
                                        List.of(ImageBlock.fromBase64("image/png", "aGVsbG8=")))),
                        null,
                        Map.of("temperature", 0.25),
                        List.of(),
                        new OutputSchema(
                                new RowTypeInfo(
                                        new TypeInformation[] {Types.STRING},
                                        new String[] {"answer"})));
        ChatHookContext copied =
                ChatHookInvoker.resolve(
                                new Hook(PythonFunction.of(MODULE, "unchanged")),
                                getClass().getClassLoader(),
                                pythonAdapter,
                                resources)
                        .apply(new HookedChatModelSetup.Context(rich, null, null));
        assertThat(ChatHookInvoker.encode(copied))
                .isEqualTo(
                        ChatHookInvoker.encode(new HookedChatModelSetup.Context(rich, null, null)));
    }

    private void checkFailures(
            BaseChatModelSetup model,
            PythonResourceAdapterImpl pythonAdapter,
            ResourceContext resources)
            throws Exception {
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
                            "model",
                            model,
                            List.of(
                                    ChatHookInvoker.resolve(
                                            new Hook(PythonFunction.of(MODULE, hook)),
                                            getClass().getClassLoader(),
                                            pythonAdapter,
                                            resources)),
                            List.of());
            assertThatThrownBy(() -> failing.chat(List.of(), Map.of(), Map.of()))
                    .as("Python hook: %s", hook)
                    .isInstanceOf(failure.getValue());
        }
    }
}
