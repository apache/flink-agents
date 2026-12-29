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

package org.apache.flink.agenticstreams.plan.contextmanagement;

import org.apache.flink.agenticstreams.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.skills.Skills;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Cuts long tool results in the messages that are sent to the model.
 *
 * <p>Nothing here changes its input or keeps state: the result is a function of the messages and
 * the policy, so a model call that is made again after a failure is sent the same messages.
 *
 * <p>A result that is longer than the limit keeps its beginning and its end, with a marker between
 * them that tells how many characters were left out. Sizes are counted in characters (Unicode code
 * points), so a result is never cut inside one. Only the text of a result counts and is cut; an
 * image or a document in a result stays where it is.
 *
 * <p>The result of the built-in {@code load_skill} tool is the instructions of a skill, which the
 * model has to keep following, so it is sent as it is. The tool of a result is known from the
 * assistant message that called it. A result whose call is not among the messages may be such
 * instructions, and is sent as it is, too.
 *
 * <p>The messages are those of the request. What a chat model adds when it prepares its request,
 * the messages of its bound prompt for example, is not seen here.
 */
final class ToolResultTruncation {

    private ToolResultTruncation() {}

    /** The messages to send for the stored {@code messages} of a request under {@code policy}. */
    static List<ChatMessage> apply(List<ChatMessage> messages, ContextManagementPolicy policy) {
        Integer maxChars = policy.getToolResultMaxChars();
        if (maxChars == null) {
            return messages;
        }
        // The tool of every call so far, by call id. A result follows its call.
        Map<String, String> tools = new HashMap<>();
        List<ChatMessage> sent = new ArrayList<>(messages.size());
        for (ChatMessage message : messages) {
            if (message == null) {
                // Left for the model call, which reports such a list.
                sent.add(null);
            } else if (message.getRole() == MessageRole.TOOL) {
                sent.add(cut(message, tools, maxChars));
            } else {
                message.getToolCalls().forEach(call -> tools.put(call.getCallId(), call.getName()));
                sent.add(message);
            }
        }
        return sent;
    }

    /** A tool message with its result cut, or the message itself when it is sent as it is. */
    private static ChatMessage cut(ChatMessage message, Map<String, String> tools, int maxChars) {
        // A tool message holds exactly one result.
        ToolResultBlock result = (ToolResultBlock) message.getBlocks().get(0);
        int chars = length(result.getText());
        String tool = tools.get(result.getCallId());
        if (chars <= maxChars || tool == null || Skills.LOAD_SKILL_TOOL.equals(tool)) {
            return message;
        }
        return message.withBlocks(
                List.of(
                        new ToolResultBlock(
                                result.getCallId(),
                                cut(result.getBlocks(), chars, maxChars),
                                result.isError(),
                                result.getMetadata())));
    }

    /**
     * Cuts the text of a result's blocks in the middle, to at most {@code maxChars} characters with
     * the marker. Every text block keeps what is left of its own text and the other blocks stay
     * where they are, so text that follows an image still follows it.
     */
    private static List<DataContentBlock> cut(
            List<DataContentBlock> blocks, int totalChars, int maxChars) {
        // Room is left for a marker that names the whole size. The smallest limit of a policy is
        // larger than any marker.
        int keep = maxChars - marker(totalChars).length();
        int head = (keep + 1) / 2;
        int tailStart = totalChars - (keep - head);
        String marker = marker(totalChars - keep);
        List<DataContentBlock> cut = new ArrayList<>(blocks.size());
        int start = 0;
        for (DataContentBlock block : blocks) {
            if (!(block instanceof TextBlock)) {
                cut.add(block);
                continue;
            }
            String text = ((TextBlock) block).getText();
            int end = start + length(text);
            StringBuilder kept = new StringBuilder();
            if (start < head) {
                kept.append(text, 0, text.offsetByCodePoints(0, Math.min(head, end) - start));
                if (end >= head) {
                    // The kept beginning ends in this block.
                    kept.append(marker);
                }
            }
            if (tailStart < end) {
                kept.append(
                        text.substring(text.offsetByCodePoints(0, Math.max(tailStart - start, 0))));
            }
            if (kept.length() > 0) {
                // A cut block keeps its metadata; an unchanged one is kept as it is.
                String keptText = kept.toString();
                cut.add(
                        keptText.equals(text)
                                ? block
                                : new TextBlock(keptText, block.getMetadata()));
            }
            start = end;
        }
        return cut;
    }

    private static String marker(int omittedChars) {
        return "\n...[" + omittedChars + " characters truncated]...\n";
    }

    /** The number of characters (code points) of a text. */
    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }
}
