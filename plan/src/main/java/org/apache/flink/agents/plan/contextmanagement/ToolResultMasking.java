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

package org.apache.flink.agents.plan.contextmanagement;

import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.agents.api.skills.Skills;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Replaces the tool results of older rounds by placeholders in the messages that are sent to the
 * model.
 *
 * <p>A round is a message that calls tools, with the results of those calls. The last rounds keep
 * their results. A result of an older round is replaced by one line that tells how much was left
 * out. A result of text only that is not longer than that line is sent as it is. Every round
 * counts, also one whose results are sent as they are.
 *
 * <p>Nothing here changes its input or keeps state: the result is a function of the messages and
 * the policy, so a model call that is made again after a failure is sent the same messages.
 *
 * <p>The round of a result is known from the message that called it. As in {@link
 * ToolResultTruncation}, the result of the built-in {@code load_skill} tool and a result whose call
 * is not among the messages are sent as they are.
 *
 * <p>A placeholder is never longer than the smallest limit of {@link ToolResultTruncation}, which
 * runs after this and leaves it as it is.
 */
final class ToolResultMasking {

    private ToolResultMasking() {}

    /** The messages to send for the stored {@code messages} of a request under {@code policy}. */
    static List<ChatMessage> apply(List<ChatMessage> messages, ContextManagementPolicy policy) {
        Integer keepLastRounds = policy.getToolResultKeepLastRounds();
        if (keepLastRounds == null) {
            return messages;
        }
        int rounds = 0;
        for (ChatMessage message : messages) {
            if (callsTools(message)) {
                rounds++;
            }
        }
        // Rounds are masked a step at a time: masking waits until that many rounds are older
        // than the kept ones, so a model call in between starts with the messages of the call
        // before it, unchanged.
        Integer stepRounds = policy.getToolResultMaskStepRounds();
        int step = stepRounds == null ? 1 : stepRounds;
        int masked = Math.max(rounds - keepLastRounds, 0) / step * step;
        if (masked == 0) {
            return messages;
        }
        // The tool of every call of a masked round so far, by call id. A result follows its call.
        Map<String, String> maskedCalls = new HashMap<>();
        List<ChatMessage> sent = new ArrayList<>(messages.size());
        int round = 0;
        for (ChatMessage message : messages) {
            if (callsTools(message)) {
                boolean old = round++ < masked;
                for (ToolCallBlock call : message.getToolCalls()) {
                    if (old) {
                        maskedCalls.put(call.getCallId(), call.getName());
                    } else {
                        // A provider can give the calls of two rounds the same id.
                        maskedCalls.remove(call.getCallId());
                    }
                }
            }
            boolean result = message != null && message.getRole() == MessageRole.TOOL;
            sent.add(result ? mask(message, maskedCalls) : message);
        }
        return sent;
    }

    /** Whether a message starts a round. A null message is left for the model call to report. */
    private static boolean callsTools(ChatMessage message) {
        return message != null && !message.getToolCalls().isEmpty();
    }

    /** A tool message with its result masked, or the message itself when it is sent as it is. */
    private static ChatMessage mask(ChatMessage message, Map<String, String> maskedCalls) {
        // A tool message holds exactly one result.
        ToolResultBlock result = (ToolResultBlock) message.getBlocks().get(0);
        String tool = maskedCalls.get(result.getCallId());
        if (tool == null || Skills.LOAD_SKILL_TOOL.equals(tool)) {
            return message;
        }
        String text = result.getText();
        int chars = text.codePointCount(0, text.length());
        int media = 0;
        for (DataContentBlock block : result.getBlocks()) {
            if (!(block instanceof TextBlock)) {
                media++;
            }
        }
        String placeholder = placeholder(chars, media, result.isError());
        if (media == 0 && chars <= placeholder.length()) {
            // The placeholder would not be shorter than the result.
            return message;
        }
        return message.withBlocks(
                List.of(
                        new ToolResultBlock(
                                result.getCallId(),
                                List.of(new TextBlock(placeholder)),
                                result.isError(),
                                result.getMetadata())));
    }

    /**
     * What stands for a masked result: how much was left out, and whether the call failed. A
     * provider that tells the model about a failed call only through the text of its result would
     * otherwise show a failed call as answered.
     */
    static String placeholder(int chars, int media, boolean failed) {
        StringBuilder text =
                new StringBuilder(failed ? "[Failed tool result" : "[Tool result")
                        .append(" omitted by context management: ")
                        .append(chars)
                        .append(chars == 1 ? " character" : " characters");
        if (media > 0) {
            text.append(", ").append(media).append(media == 1 ? " media block" : " media blocks");
        }
        return text.append(']').toString();
    }
}
