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
import org.apache.flink.agents.api.hooks.CallRejectedException;
import org.apache.flink.agents.api.hooks.ChatCallArguments;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.plan.hooks.FunctionHook;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.python.utils.PythonResourceAdapterImpl;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ChatHookBridgeTest {
    private static final String MODULE = "flink_agents.runtime.tests.chat_hook_bridge";

    public static ChatHookContext before(ChatHookContext context) {
        ChatCallRequest request = context.getRequest();
        assertThat(request.getModelName()).isEqualTo("fixture");
        ChatCallArguments args = request.getArguments();
        String text = args.getMessages().get(0).getText() + "-java";
        return context.withArguments(
                args.toBuilder().setMessages(List.of(ChatMessage.user(text))).build());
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
                        .setTools(List.of())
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
        FunctionHook hook = new FunctionHook(new PythonFunction(MODULE, name));
        hook.setPythonResourceAdapter(adapter);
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

        HookedChatModelSetup addTool =
                new HookedChatModelSetup(
                        model, List.of(pythonHook("add_tool", pythonAdapter)), List.of());
        assertThatThrownBy(() -> addTool.chat(List.of(), List.of(mock(Tool.class)), Map.of(), null))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage(
                        "Cross-language chat hooks do not support non-empty tool lists");
        assertThatThrownBy(() -> addTool.chat(List.of(), List.of(), Map.of(), null))
                .isInstanceOf(HookExecutionException.class)
                .hasStackTraceContaining(
                        "Cross-language chat hooks do not support non-empty tool lists");

        HookedChatModelSetup addSchema =
                new HookedChatModelSetup(
                        model, List.of(pythonHook("add_schema", pythonAdapter)), List.of());
        for (Object schema :
                List.of(String.class, new OutputSchema(new RowTypeInfo(Types.STRING)))) {
            assertThatThrownBy(() -> addSchema.chat(List.of(), List.of(), Map.of(), schema))
                    .isInstanceOf(HookExecutionException.class)
                    .hasRootCauseMessage("Cross-language chat hooks do not support output schemas");
        }
        assertThatThrownBy(() -> addSchema.chat(List.of(), List.of(), Map.of(), null))
                .isInstanceOf(HookExecutionException.class)
                .hasStackTraceContaining("Cross-language chat hooks do not support output schemas");

        UnaryOperator<ChatHookContext> post = pythonHook("copy_request", pythonAdapter);
        HookedChatModelSetup invalidPost =
                new HookedChatModelSetup(model, List.of(), List.of(post));
        List<ChatMessage> messages = List.of(new ChatMessage(MessageRole.USER, "hello"));
        assertThatThrownBy(() -> invalidPost.chat(messages, Map.of(), Map.of()))
                .isInstanceOf(HookExecutionException.class)
                .hasStackTraceContaining("A post-hook may only replace the result");

        BaseChatModelSetup delegate = mock(BaseChatModelSetup.class);
        when(delegate.getConnectionName()).thenReturn(model.getConnectionName());
        when(delegate.getResourceContext()).thenReturn(model.getResourceContext());
        when(delegate.chat(messages, List.of(), Map.of(), String.class))
                .thenReturn(new ChatResult(new ChatMessage(MessageRole.ASSISTANT, "done")));
        HookedChatModelSetup postOnly =
                new HookedChatModelSetup(delegate, List.of(), List.of(post));
        assertThatThrownBy(() -> postOnly.chat(messages, List.of(), Map.of(), String.class))
                .isInstanceOf(HookExecutionException.class)
                .hasRootCauseMessage("Cross-language chat hooks do not support output schemas");
        verify(delegate).chat(messages, List.of(), Map.of(), String.class);
    }
}
