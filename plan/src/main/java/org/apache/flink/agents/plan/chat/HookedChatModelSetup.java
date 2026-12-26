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

package org.apache.flink.agents.plan.chat;

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.chat.model.StructuredOutputStrategy;
import org.apache.flink.agents.api.hooks.CallRejectedException;
import org.apache.flink.agents.api.hooks.ChatCallArguments;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.utils.JsonValueCopy;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.plan.utils.CancellationUtils;
import org.apache.flink.util.ExceptionUtils;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/** Non-owning setup view. Both chat overloads enter exactly one hook chain. */
public final class HookedChatModelSetup extends BaseChatModelSetup {
    private final BaseChatModelSetup delegate;
    private final List<UnaryOperator<ChatHookContext>> pre;
    private final List<UnaryOperator<ChatHookContext>> post;

    public HookedChatModelSetup(
            BaseChatModelSetup delegate,
            List<UnaryOperator<ChatHookContext>> pre,
            List<UnaryOperator<ChatHookContext>> post) {
        super(
                new ResourceDescriptor(
                        HookedChatModelSetup.class.getName(),
                        Map.of("connection", delegate.getConnectionName())),
                delegate.getResourceContext());
        this.delegate = delegate;
        this.pre = List.copyOf(pre);
        this.post = List.copyOf(post);
    }

    /** Inspect bridge capabilities while keeping calls on the hooked view. */
    public static BaseChatModelSetup unwrap(BaseChatModelSetup model) {
        while (model instanceof HookedChatModelSetup) {
            model = ((HookedChatModelSetup) model).getDelegate();
        }
        return model;
    }

    public BaseChatModelSetup getDelegate() {
        return delegate;
    }

    public List<UnaryOperator<ChatHookContext>> getPreHooks() {
        return pre;
    }

    public List<UnaryOperator<ChatHookContext>> getPostHooks() {
        return post;
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            Map<String, Object> modelParams) {
        return invoke(
                ChatCallArguments.builder(messages)
                        .setPromptArgs(promptArgs)
                        .setModelParams(modelParams)
                        .build(),
                null,
                null);
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        return invoke(
                ChatCallArguments.builder(messages).setModelParams(modelParams).build(),
                Objects.requireNonNull(tools),
                outputSchema);
    }

    private ChatResult invoke(
            ChatCallArguments arguments,
            @Nullable List<Tool> tools,
            @Nullable Object outputSchema) {
        ChatCallRequest request = ChatCallRequest.of(delegate.getModel(), arguments);
        Context context = new Context(pre.isEmpty() ? request : snapshot(request), null, null);
        for (UnaryOperator<ChatHookContext> hook : pre) {
            apply(hook, context);
            if (tools != null && context.getRequest().getArguments().getPromptArgs() != null) {
                throw new HookExecutionException(
                        "Cannot set prompt arguments on a prepared chat request", null);
            }
            if (context.rejection != null) {
                throw new CallRejectedException(context.rejection);
            }
            if (context.getResult() != null) {
                break;
            }
        }
        ChatCallArguments args = context.getRequest().getArguments();
        ChatCallRequest postRequest = validateAndSnapshot(context.getRequest());
        ChatResult result = context.getResult();
        if (result == null) {
            result =
                    tools == null
                            ? delegate.chat(
                                    args.getMessages(), args.getPromptArgs(), args.getModelParams())
                            : delegate.chat(
                                    args.getMessages(), tools, args.getModelParams(), outputSchema);
        }
        Objects.requireNonNull(result, "Chat model must return a ChatResult");
        for (UnaryOperator<ChatHookContext> hook : post) {
            Context postContext = new Context(snapshot(postRequest), result, null);
            apply(hook, postContext);
            result = postContext.getResult();
        }
        return result;
    }

    private ChatCallRequest validateAndSnapshot(ChatCallRequest request) {
        if (pre.isEmpty() && post.isEmpty()) {
            return null;
        }
        ChatCallRequest copy = snapshot(request);
        return post.isEmpty() ? null : copy;
    }

    private static void apply(UnaryOperator<ChatHookContext> hook, ChatHookContext context) {
        try {
            if (hook.apply(context) != context) {
                throw new IllegalArgumentException("A chat hook must return the supplied context");
            }
        } catch (Exception error) {
            UncapturableException.rethrowIfPresent(error);
            if (CancellationUtils.isCancellation(error)
                    || error instanceof HookExecutionException) {
                ExceptionUtils.rethrow(error);
            }
            String name = context.getRequest().getModelName();
            throw new HookExecutionException(
                    name == null ? "Chat hook failed" : "Hook failed for model " + name, error);
        }
    }

    /** Copy messages and JSON arguments for an isolated hook request. */
    private static ChatCallRequest snapshot(ChatCallRequest request) {
        try {
            ChatCallArguments args = request.getArguments();
            List<ChatMessage> messages = new ArrayList<>();
            for (ChatMessage message : args.getMessages()) {
                messages.add(ChatMessage.fromMap(message.toMap()));
            }
            return ChatCallRequest.of(
                    request.getModelName(),
                    args.toBuilder()
                            .setMessages(messages)
                            .setPromptArgs(copyMap(args.getPromptArgs(), "promptArgs"))
                            .setModelParams(copyMap(args.getModelParams(), "modelParams"))
                            .build());
        } catch (Exception error) {
            UncapturableException.rethrowIfPresent(error);
            if (CancellationUtils.isCancellation(error)) {
                ExceptionUtils.rethrow(error);
            }
            throw new HookExecutionException("Cannot snapshot chat hook request", error);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyMap(Map<String, Object> map, String path) {
        return (Map<String, Object>) JsonValueCopy.copy(map, path, false);
    }

    public static final class Context implements ChatHookContext {
        private ChatCallRequest request;
        private ChatResult result;
        private String rejection;

        public Context(ChatCallRequest request, ChatResult result, String rejection) {
            this.request = Objects.requireNonNull(request);
            this.result = result;
            this.rejection = rejection;
        }

        public String getRejection() {
            return rejection;
        }

        @Override
        public ChatCallRequest getRequest() {
            return request;
        }

        @Override
        public ChatResult getResult() {
            return result;
        }

        private void checkNotRejected() {
            if (rejection != null) {
                throw new IllegalStateException("Chat call has already been rejected");
            }
        }

        @Override
        public ChatHookContext replaceArguments(ChatCallArguments arguments) {
            checkNotRejected();
            if (result != null) {
                throw new IllegalArgumentException(
                        "Can only replace arguments before calling the model");
            }
            request = ChatCallRequest.of(request.getModelName(), arguments);
            return this;
        }

        @Override
        public ChatHookContext setResult(ChatResult updated) {
            checkNotRejected();
            result = Objects.requireNonNull(updated);
            return this;
        }

        @Override
        public ChatHookContext rejectChatCall(String reason) {
            checkNotRejected();
            if (result != null) {
                throw new IllegalStateException("Cannot reject a completed model call");
            }
            rejection = Objects.requireNonNull(reason);
            return this;
        }
    }

    @Override
    public void open() {}

    @Override
    public void close() {}

    @Override
    public Map<String, Object> getParameters() {
        return delegate.getParameters();
    }

    @Override
    public void setMetricGroup(FlinkAgentsMetricGroup group) {
        delegate.setMetricGroup(group);
    }

    @Override
    public void recordTokenMetrics(
            FlinkAgentsMetricGroup group, String name, long prompt, long completion) {
        delegate.recordTokenMetrics(group, name, prompt, completion);
    }

    @Override
    public List<ChatMessage> prepareRequestMessages(
            List<ChatMessage> messages, Map<String, Object> args) {
        return delegate.prepareRequestMessages(messages, args);
    }

    @Override
    public boolean willApplyNativeStructuredOutput(Object schema) {
        return delegate.willApplyNativeStructuredOutput(schema);
    }

    @Override
    public String getConnectionName() {
        return delegate.getConnectionName();
    }

    @Override
    public String getModel() {
        return delegate.getModel();
    }

    @Override
    public Object getPrompt() {
        return delegate.getPrompt();
    }

    @Override
    public List<String> getToolNames() {
        return delegate.getToolNames();
    }

    @Override
    public List<String> getSubagentNames() {
        return delegate.getSubagentNames();
    }

    @Override
    public List<Tool> getTools() {
        return delegate.getTools();
    }

    @Override
    public List<String> getSkills() {
        return delegate.getSkills();
    }

    @Override
    public String getSkillDiscoveryPrompt() {
        return delegate.getSkillDiscoveryPrompt();
    }

    @Override
    public List<String> getAllowedCommands() {
        return delegate.getAllowedCommands();
    }

    @Override
    public List<String> getAllowedScriptDirs() {
        return delegate.getAllowedScriptDirs();
    }

    @Override
    public StructuredOutputStrategy getStructuredOutputStrategy() {
        return delegate.getStructuredOutputStrategy();
    }
}
