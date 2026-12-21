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

import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementOptions;
import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.configuration.ConfigOption;
import org.apache.flink.agents.api.configuration.ReadableConfiguration;

import java.util.List;
import java.util.function.IntConsumer;

/**
 * The context management of the built-in chat action: which policy an agent declares, and what a
 * policy makes of the messages of a request before they are sent to a model.
 *
 * <p>The chat action hands over the stored messages and the policy. Which steps a policy turns on,
 * and their order, is decided here: tool result masking first, then tool result truncation, which
 * cuts the results that masking kept.
 */
public final class ContextManager {

    private ContextManager() {}

    /**
     * The default policy of an agent, declared by its {@link ContextManagementOptions}; disabled
     * when none of them is set.
     *
     * @throws IllegalArgumentException if a configured value is not an integer or is out of range,
     *     or the step of masking is set without masking; the message names the configuration key
     */
    public static ContextManagementPolicy defaultPolicy(ReadableConfiguration config) {
        ContextManagementPolicy.Builder policy = ContextManagementPolicy.builder();
        set(
                config,
                ContextManagementOptions.TOOL_RESULTS_MAX_CHARS,
                ContextManagementPolicy.MIN_TOOL_RESULT_MAX_CHARS,
                policy,
                policy::toolResultMaxChars);
        set(
                config,
                ContextManagementOptions.TOOL_RESULTS_KEEP_LAST_ROUNDS,
                1,
                policy,
                policy::toolResultKeepLastRounds);
        String keepLastKey = ContextManagementOptions.TOOL_RESULTS_KEEP_LAST_ROUNDS.getKey();
        String stepKey = ContextManagementOptions.TOOL_RESULTS_MASK_STEP_ROUNDS.getKey();
        if (config.getStr(stepKey, null) != null && config.getStr(keepLastKey, null) == null) {
            // The policy has the same rule, in the names of its fields. Here both options are
            // named by their keys.
            throw new IllegalArgumentException(
                    stepKey + " is set without " + keepLastKey + ", which switches masking on");
        }
        set(
                config,
                ContextManagementOptions.TOOL_RESULTS_MASK_STEP_ROUNDS,
                1,
                policy,
                policy::toolResultMaskStepRounds);
        return policy.build();
    }

    /**
     * Sets the value of an option in the policy, when the option is set. The policy is built with
     * each value, so a value it does not accept is reported by the key of its option.
     */
    private static void set(
            ReadableConfiguration config,
            ConfigOption<Integer> option,
            int min,
            ContextManagementPolicy.Builder policy,
            IntConsumer setter) {
        String key = option.getKey();
        try {
            Integer value = config.get(option);
            if (value != null) {
                setter.accept(value);
                policy.build();
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    key
                            + " must be an integer between "
                            + min
                            + " and "
                            + Integer.MAX_VALUE
                            + ", got '"
                            + config.getStr(key, null)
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
        return ToolResultTruncation.apply(ToolResultMasking.apply(messages, policy), policy);
    }
}
