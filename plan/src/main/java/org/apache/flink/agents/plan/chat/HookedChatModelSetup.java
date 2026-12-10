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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.chat.model.StructuredOutputStrategy;
import org.apache.flink.agents.api.hooks.CallRejectedException;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.plan.utils.CancellationUtils;
import org.apache.flink.util.ExceptionUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/** Non-owning setup view. Both chat overloads enter exactly one hook chain. */
public final class HookedChatModelSetup extends BaseChatModelSetup {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final BaseChatModelSetup delegate;
    private final String target;
    private final List<UnaryOperator<ChatHookContext>> pre;
    private final List<UnaryOperator<ChatHookContext>> post;

    public HookedChatModelSetup(
            String target,
            BaseChatModelSetup delegate,
            List<UnaryOperator<ChatHookContext>> pre,
            List<UnaryOperator<ChatHookContext>> post) {
        super(
                new ResourceDescriptor(null, HookedChatModelSetup.class.getName(), Map.of()),
                delegate.getResourceContext());
        this.target = target;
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
        return invoke(new ChatCallRequest(target, messages, promptArgs, modelParams, null, null));
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        return invoke(
                new ChatCallRequest(
                        target,
                        messages,
                        null,
                        modelParams,
                        Objects.requireNonNull(tools),
                        outputSchema));
    }

    private ChatResult invoke(ChatCallRequest request) {
        ChatHookContext context = new Context(request, null, null);
        for (UnaryOperator<ChatHookContext> hook : pre) {
            context = apply(hook, context);
            if (context instanceof Context && ((Context) context).rejection != null) {
                throw new CallRejectedException(((Context) context).rejection);
            }
            if (context.getResult() != null) {
                break;
            }
        }
        request = context.getRequest();
        ChatCallRequest snapshot = post.isEmpty() ? null : snapshot(request);
        ChatResult result = context.getResult();
        if (result == null) {
            if (request.getTools() == null) {
                if (request.getOutputSchema() != null) {
                    // The three-argument Java entry has no schema parameter.
                    result =
                            delegate.chat(
                                    delegate.prepareRequestMessages(
                                            request.getMessages(), request.getPromptArgs()),
                                    delegate.getTools(),
                                    request.getModelParams(),
                                    request.getOutputSchema());
                } else {
                    result =
                            delegate.chat(
                                    request.getMessages(),
                                    request.getPromptArgs(),
                                    request.getModelParams());
                }
            } else {
                result =
                        delegate.chat(
                                request.getMessages(),
                                request.getTools(),
                                request.getModelParams(),
                                request.getOutputSchema());
            }
        }
        Objects.requireNonNull(result, "Chat model must return a ChatResult");
        for (UnaryOperator<ChatHookContext> hook : post) {
            result = apply(hook, new Context(snapshot(snapshot), result, null)).getResult();
        }
        return result;
    }

    private ChatHookContext apply(UnaryOperator<ChatHookContext> hook, ChatHookContext context) {
        try {
            ChatHookContext updated = hook.apply(context);
            validateOutput(context, updated);
            return updated;
        } catch (Exception error) {
            UncapturableException.rethrowIfPresent(error);
            if (CancellationUtils.isCancellation(error)
                    || error instanceof HookExecutionException) {
                ExceptionUtils.rethrow(error);
            }
            throw new HookExecutionException("Hook failed for model " + target, error);
        }
    }

    public static void validateOutput(ChatHookContext context, ChatHookContext updated) {
        if (updated == null
                || updated.getRequest() == null
                || !context.getRequest().getModelName().equals(updated.getRequest().getModelName())
                || (context.getResult() != null
                        && (updated.getResult() == null
                                || updated.getRequest() != context.getRequest()
                                || (updated instanceof Context
                                        && ((Context) updated).rejection != null)))) {
            throw new IllegalArgumentException("Hook returned an invalid chat context");
        }
    }

    /** Copy request data without cloning resources or executable schema classes. */
    public static ChatCallRequest snapshot(ChatCallRequest request) {
        try {
            List<ChatMessage> messages = new ArrayList<>();
            for (ChatMessage message : request.getMessages()) {
                messages.add(ChatMessage.fromMap(MAPPER.convertValue(message, Map.class)));
            }
            return new ChatCallRequest(
                    request.getModelName(),
                    messages,
                    copyMap(request.getPromptArgs()),
                    copyMap(request.getModelParams()),
                    request.getTools() == null ? null : new ArrayList<>(request.getTools()),
                    request.getOutputSchema());
        } catch (Exception error) {
            UncapturableException.rethrowIfPresent(error);
            if (CancellationUtils.isCancellation(error)) {
                ExceptionUtils.rethrow(error);
            }
            throw new HookExecutionException("Cannot snapshot chat hook request", error);
        }
    }

    private static Map<String, Object> copyMap(Map<String, Object> map) {
        return map == null ? null : MAPPER.convertValue(map, Map.class);
    }

    public static final class Context implements ChatHookContext {
        private final ChatCallRequest request;
        private final ChatResult result;
        private final String rejection;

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

        @Override
        public ChatHookContext withRequest(ChatCallRequest updated) {
            if (result != null || !request.getModelName().equals(updated.getModelName())) {
                throw new IllegalArgumentException(
                        "Can only replace the request before calling the same model");
            }
            return new Context(updated, null, null);
        }

        @Override
        public ChatHookContext withResult(ChatResult updated) {
            return new Context(request, Objects.requireNonNull(updated), null);
        }

        @Override
        public ChatHookContext reject(String reason) {
            if (result != null) {
                throw new IllegalStateException("Cannot reject a completed model call");
            }
            return new Context(request, null, Objects.requireNonNull(reason));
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
