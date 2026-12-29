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
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.tools.Tool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What a {@link QualitySignal} sees for one model round: the conversation the candidate received
 * (the original request plus every completed round, tool results included), the candidate's
 * response, the tools the candidate had, and where the request stands in the escalation tiers.
 */
@Experimental(since = ApiVersions.V1_0_0)
public final class QualityContext {
    private final UUID requestId;
    private final String router;
    private final String candidate;
    private final int tierIndex;
    private final List<String> tiers;
    private final List<ChatMessage> messages;
    private final Map<String, Object> promptArgs;
    private final ChatResult response;
    private final List<Tool> tools;

    /**
     * Takes read-only snapshots of the lists and prompt arguments. Tool instances and values nested
     * in prompt arguments remain shared.
     */
    public QualityContext(
            UUID requestId,
            String router,
            String candidate,
            int tierIndex,
            List<String> tiers,
            List<ChatMessage> messages,
            Map<String, Object> promptArgs,
            ChatResult response,
            List<Tool> tools) {
        this.requestId = Objects.requireNonNull(requestId, "requestId");
        this.router = Objects.requireNonNull(router, "router");
        this.candidate = Objects.requireNonNull(candidate, "candidate");
        this.tierIndex = tierIndex;
        this.tiers = new ArrayList<>(List.copyOf(tiers));
        this.messages = new ArrayList<>(List.copyOf(messages));
        this.promptArgs =
                promptArgs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(promptArgs);
        this.response = Objects.requireNonNull(response, "response");
        this.tools = tools == null ? new ArrayList<>() : new ArrayList<>(tools);
    }

    /** The initial request id of the routed request. */
    public UUID getRequestId() {
        return requestId;
    }

    /** The router the request was sent to. */
    public String getRouter() {
        return router;
    }

    /** The candidate that produced {@link #getResponse()}. */
    public String getCandidate() {
        return candidate;
    }

    /** Position of {@link #getCandidate()} in {@link #getTiers()}, cheapest first. */
    public int getTierIndex() {
        return tierIndex;
    }

    /** The declared escalation tiers, cheapest first. */
    public List<String> getTiers() {
        return Collections.unmodifiableList(tiers);
    }

    /**
     * The messages the candidate received for this round: its bound prompt, rendered with the
     * prompt arguments, followed by the conversation. For a candidate declared in Python the prompt
     * is rendered on the Python side, so this is the conversation as sent.
     */
    public List<ChatMessage> getMessages() {
        return Collections.unmodifiableList(messages);
    }

    /** The request's prompt arguments. */
    public Map<String, Object> getPromptArgs() {
        return Collections.unmodifiableMap(promptArgs);
    }

    /** The candidate's response for this round: text, tool calls, or both. */
    public ChatResult getResponse() {
        return response;
    }

    /** The tools bound to the candidate, in declaration order; empty when it has none. */
    public List<Tool> getTools() {
        return Collections.unmodifiableList(tools);
    }

    /** The text of the last user message, or an empty string when there is none. */
    public String lastUserMessage() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage message = messages.get(i);
            if (message.getRole()
                    == org.apache.flink.agenticstreams.api.chat.messages.MessageRole.USER) {
                String text = message.getText();
                return text == null ? "" : text;
            }
        }
        return "";
    }
}
