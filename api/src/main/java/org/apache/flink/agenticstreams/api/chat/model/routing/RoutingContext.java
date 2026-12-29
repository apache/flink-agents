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

package org.apache.flink.agenticstreams.api.chat.model.routing;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Read-only view a routing executor sees when deciding which model to route to.
 *
 * <p>It exposes the request id, the request messages, prompt args, and the router's candidates
 * (name + description). It intentionally does <b>not</b> expose a chat-invocation API, so a {@link
 * CustomRoutingExecutor} cannot make a hidden synchronous model call; observable LLM-as-router is
 * provided by the framework-managed {@code Strategies.llm(...)} strategy instead.
 *
 * <p>The messages are those the selected model will be sent: the context management policy of the
 * request is applied before the route is resolved, so a tool result it cut is cut here, too.
 *
 * <p>Messages, their blocks, tool inputs and metadata are immutable snapshots and safe to share.
 * The message list and prompt-args map are defensive copies. Values nested in prompt args remain
 * shared; routing strategies must treat those values as read-only.
 */
@Experimental(since = ApiVersions.V1_0_0)
public final class RoutingContext {

    private final UUID requestId;
    private final String router;
    private final List<ChatMessage> messages;
    private final Map<String, Object> promptArgs;
    private final List<RoutingCandidate> candidates;
    private final String defaultModel;

    public RoutingContext(
            UUID requestId,
            String router,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            List<RoutingCandidate> candidates) {
        this(requestId, router, messages, promptArgs, candidates, null);
    }

    public RoutingContext(
            UUID requestId,
            String router,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            List<RoutingCandidate> candidates,
            String defaultModel) {
        this.requestId = requestId;
        this.router = router;
        // Keep List.copyOf's null-element check, but let Kryo populate the stored list.
        this.messages =
                messages == null ? new ArrayList<>() : new ArrayList<>(List.copyOf(messages));
        this.promptArgs =
                promptArgs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(promptArgs);
        this.candidates = candidates == null ? new ArrayList<>() : new ArrayList<>(candidates);
        this.defaultModel = defaultModel;
    }

    /**
     * Id of the initial chat request being routed. Lets strategies correlate their own logs with
     * the framework's events, and enables deterministic per-request policies (e.g. hash-based A/B
     * splits).
     */
    public UUID getRequestId() {
        return requestId;
    }

    /** Name of the router resource handling this request. */
    public String getRouter() {
        return router;
    }

    /** The router's declared default model — where abstains resolve — if one is configured. */
    public Optional<String> getDefaultModel() {
        return Optional.ofNullable(defaultModel);
    }

    public List<ChatMessage> getMessages() {
        return Collections.unmodifiableList(messages);
    }

    public Map<String, Object> getPromptArgs() {
        return Collections.unmodifiableMap(promptArgs);
    }

    public List<RoutingCandidate> getCandidates() {
        return Collections.unmodifiableList(candidates);
    }

    /**
     * Content of the first user message, or an empty string if there is none. Note that when the
     * request carries conversation history this is the <b>oldest</b> user turn; strategies that
     * should react to the current question want {@link #lastUserMessage()}.
     */
    public String firstUserMessage() {
        for (ChatMessage message : messages) {
            if (message.getRole() == MessageRole.USER) {
                return message.getText();
            }
        }
        return "";
    }

    /**
     * Content of the most recent user message, or an empty string if there is none. This is the
     * current question in a multi-turn conversation and the default input for rule/keyword
     * strategies.
     */
    public String lastUserMessage() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage message = messages.get(i);
            if (message.getRole() == MessageRole.USER) {
                return message.getText();
            }
        }
        return "";
    }
}
