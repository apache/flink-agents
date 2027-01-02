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

package org.apache.flink.agenticstreams.plan.hooks;

import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.hooks.CallRejectedException;
import org.apache.flink.agenticstreams.api.hooks.ChatCallArguments;
import org.apache.flink.agenticstreams.api.hooks.ChatCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.HookExecutionException;
import org.apache.flink.agenticstreams.api.utils.JsonValueCopy;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.plan.utils.CancellationUtils;
import org.apache.flink.util.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/** Ordered hooks for a setup. Each attempt has its own context, independent of the cached chain. */
@Internal
public final class ChatHookChain {
    private static final Logger LOG = LoggerFactory.getLogger(ChatHookChain.class);

    public static final ChatHookChain EMPTY = new ChatHookChain(List.of(), List.of());

    private final List<NamedHook> pre;
    private final List<NamedHook> post;

    public ChatHookChain(List<NamedHook> pre, List<NamedHook> post) {
        this.pre = List.copyOf(pre);
        this.post = List.copyOf(post);
    }

    public List<NamedHook> getPreHooks() {
        return pre;
    }

    public List<NamedHook> getPostHooks() {
        return post;
    }

    public boolean isEmpty() {
        return pre.isEmpty() && post.isEmpty();
    }

    /** A supplied result skips the provider. It still goes through the post-hooks. */
    public ChatHookContext runPre(ChatCallRequest request) {
        Context context = new Context(pre.isEmpty() ? request : snapshot(request), null);
        for (NamedHook hook : pre) {
            hook.apply(context);
            if (context.rejection != null) {
                throw new CallRejectedException(context.rejection);
            }
            if (context.result != null) {
                break;
            }
        }
        return context;
    }

    /** Only the response flows between post-hooks. Each sees the same effective request. */
    public ChatResult runPost(ChatCallRequest request, ChatResult result) {
        for (NamedHook hook : post) {
            Context context = new Context(snapshot(request), Objects.requireNonNull(result));
            hook.apply(context);
            result = context.result;
        }
        return result;
    }

    /** The registration name belongs to the binding, not the shared function. */
    public static final class NamedHook implements UnaryOperator<ChatHookContext> {
        private final String name;
        private final UnaryOperator<ChatHookContext> delegate;

        public NamedHook(String name, UnaryOperator<ChatHookContext> delegate) {
            this.name = name;
            this.delegate = delegate;
        }

        @Override
        public ChatHookContext apply(ChatHookContext context) {
            try {
                if (delegate.apply(context) != context) {
                    throw new IllegalArgumentException(
                            "A chat hook must return the supplied context");
                }
                return context;
            } catch (Exception error) {
                UncapturableException.rethrowIfPresent(error);
                if (CancellationUtils.isCancellation(error)) {
                    ExceptionUtils.rethrow(error);
                }
                throw new HookExecutionException(
                        "Hook '"
                                + name
                                + "' failed for model "
                                + context.getRequest().getSetupName(),
                        error);
            }
        }
    }

    public static ChatCallRequest snapshot(ChatCallRequest request) {
        try {
            ChatCallArguments args = request.getArguments();
            List<ChatMessage> messages = new ArrayList<>();
            for (ChatMessage message : args.getMessages()) {
                messages.add(ChatMessage.fromMap(message.toMap()));
            }
            return withArguments(
                    request,
                    args.toBuilder()
                            .setMessages(messages)
                            .setModelParams(copyParams(args.getModelParams()))
                            .build());
        } catch (Exception error) {
            UncapturableException.rethrowIfPresent(error);
            if (CancellationUtils.isCancellation(error)
                    || error instanceof HookExecutionException) {
                ExceptionUtils.rethrow(error);
            }
            throw new HookExecutionException("Cannot snapshot chat hook request", error);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> copyParams(Map<String, Object> params) {
        try {
            return (Map<String, Object>) JsonValueCopy.copy(params, "modelParams", false);
        } catch (IllegalArgumentException error) {
            throw new HookExecutionException("Chat hooks require JSON model parameters", error);
        }
    }

    private static ChatCallRequest withArguments(ChatCallRequest request, ChatCallArguments args) {
        return ChatCallRequest.of(
                request.getSetupName(), args, request.getOutputSchema(), request.areToolsAllowed());
    }

    public static final class Context implements ChatHookContext {
        private ChatCallRequest request;
        private ChatResult result;
        private ChatMessage replacement;
        private String rejection;

        public Context(ChatCallRequest request, @Nullable ChatResult result) {
            this.request = Objects.requireNonNull(request);
            this.result = result;
        }

        /** Only explicit message replacements should cross back to the caller. */
        @Nullable
        public ChatMessage getReplacement() {
            return replacement;
        }

        @Nullable
        public String getRejection() {
            return rejection;
        }

        @Override
        public ChatCallRequest getRequest() {
            return request;
        }

        @Override
        public ChatResult getResult() {
            // Neither message blocks nor nested invocation metadata may leak through the getter.
            return result == null ? null : ChatResult.fromMap(result.toMap());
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
            if (!request.areToolsAllowed() && !arguments.getToolNames().isEmpty()) {
                LOG.warn(
                        "Ignoring tool selection for setup '{}' because tools are disabled.",
                        request.getSetupName());
                arguments = arguments.toBuilder().setToolNames(List.of()).build();
            }
            request = withArguments(request, arguments);
            return this;
        }

        @Override
        public ChatHookContext setResultMessage(ChatMessage message) {
            checkNotRejected();
            result =
                    result == null
                            ? new ChatResult(message)
                            : new ChatResult(
                                    message,
                                    result.getModel(),
                                    result.getResponseId(),
                                    result.getUsage(),
                                    result.getFinishReason(),
                                    result.getMetadata());
            replacement = message;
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
}
