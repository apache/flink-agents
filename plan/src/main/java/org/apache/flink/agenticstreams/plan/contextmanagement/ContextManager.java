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

import org.apache.flink.agenticstreams.api.chat.contextmanagement.ContextManagementOptions;
import org.apache.flink.agenticstreams.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.configuration.ReadableConfiguration;

import java.util.List;

/**
 * The context management of the built-in chat action: which policy an agent declares, and what a
 * policy makes of the messages of a request before they are sent to a model.
 *
 * <p>The chat action hands over the stored messages and the policy. Which steps a policy turns on,
 * and their order, is decided here. Tool result truncation is the only step so far.
 */
public final class ContextManager {

    private ContextManager() {}

    /**
     * The default policy of an agent, declared by its {@link ContextManagementOptions}; disabled
     * when none of them is set.
     *
     * @throws IllegalArgumentException if a configured value is not an integer or is out of range,
     *     named by its configuration key
     */
    public static ContextManagementPolicy defaultPolicy(ReadableConfiguration config) {
        String key = ContextManagementOptions.TOOL_RESULTS_MAX_CHARS.getKey();
        try {
            Integer maxChars = config.get(ContextManagementOptions.TOOL_RESULTS_MAX_CHARS);
            return maxChars == null
                    ? ContextManagementPolicy.disabled()
                    : ContextManagementPolicy.builder().toolResultMaxChars(maxChars).build();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    key
                            + " must be an integer between "
                            + ContextManagementPolicy.MIN_TOOL_RESULT_MAX_CHARS
                            + " and "
                            + Integer.MAX_VALUE
                            + ", got '"
                            + config.getString(key, null)
                            + "'",
                    e);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid " + key + ": " + e.getMessage(), e);
        }
    }

    /**
     * The messages to send to a model for the stored {@code messages} of a request under {@code
     * policy}. The stored messages are not changed.
     */
    public static List<ChatMessage> apply(
            List<ChatMessage> messages, ContextManagementPolicy policy) {
        return ToolResultTruncation.apply(messages, policy);
    }
}
