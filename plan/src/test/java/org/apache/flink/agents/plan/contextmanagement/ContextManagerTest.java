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
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link ContextManager}: the agent's default {@link ContextManagementPolicy}, read from
 * its configuration, and the entry point that applies a policy. How a result is cut is covered by
 * {@code ToolResultTruncationTest}, how the results of older rounds are masked by {@code
 * ToolResultMaskingTest}.
 */
class ContextManagerTest {

    private static final String KEY = "context-management.tool-results.max-chars";
    private static final String KEEP_LAST = "context-management.tool-results.keep-last-rounds";
    private static final String STEP = "context-management.tool-results.mask-step-rounds";

    @Test
    void theOptionSetsTheLimitOfTheDefaultPolicy() {
        AgentConfiguration typed = new AgentConfiguration();
        assertThat(ContextManager.defaultPolicy(typed))
                .isEqualTo(ContextManagementPolicy.disabled());
        typed.set(ContextManagementOptions.TOOL_RESULTS_MAX_CHARS, 8000);
        // A value from a configuration file is text.
        AgentConfiguration written = new AgentConfiguration(Map.of(KEY, "8000"));

        ContextManagementPolicy expected =
                ContextManagementPolicy.builder().toolResultMaxChars(8000).build();
        assertThat(ContextManager.defaultPolicy(typed)).isEqualTo(expected);
        assertThat(ContextManager.defaultPolicy(written)).isEqualTo(expected);
    }

    @Test
    void aValueThatIsNotALimitIsReportedByItsConfigurationKey() {
        assertThatThrownBy(
                        () -> ContextManager.defaultPolicy(new AgentConfiguration(Map.of(KEY, 50))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "Invalid " + KEY + ": tool_result_max_chars must be at least 100, got 50");
        for (String notALimit : new String[] {"many", "3000000000"}) {
            assertThatThrownBy(
                            () ->
                                    ContextManager.defaultPolicy(
                                            new AgentConfiguration(Map.of(KEY, notALimit))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(
                            KEY
                                    + " must be an integer between 100 and 2147483647, got '"
                                    + notALimit
                                    + "'");
        }
    }

    @Test
    void theOptionsOfMaskingSetItInTheDefaultPolicy() {
        AgentConfiguration typed = new AgentConfiguration();
        typed.set(ContextManagementOptions.TOOL_RESULTS_KEEP_LAST_ROUNDS, 3);
        assertThat(ContextManager.defaultPolicy(typed))
                .isEqualTo(ContextManagementPolicy.builder().toolResultKeepLastRounds(3).build());
        typed.set(ContextManagementOptions.TOOL_RESULTS_MASK_STEP_ROUNDS, 5);
        typed.set(ContextManagementOptions.TOOL_RESULTS_MAX_CHARS, 8000);
        // Values from a configuration file are text.
        AgentConfiguration written =
                new AgentConfiguration(Map.of(KEY, "8000", KEEP_LAST, "3", STEP, "5"));

        ContextManagementPolicy expected =
                ContextManagementPolicy.builder()
                        .toolResultMaxChars(8000)
                        .toolResultKeepLastRounds(3)
                        .toolResultMaskStepRounds(5)
                        .build();
        assertThat(ContextManager.defaultPolicy(typed)).isEqualTo(expected);
        assertThat(ContextManager.defaultPolicy(written)).isEqualTo(expected);
    }

    @Test
    void aValueOfMaskingThatIsNotValidIsReportedByItsConfigurationKey() {
        assertThatThrownBy(
                        () ->
                                ContextManager.defaultPolicy(
                                        new AgentConfiguration(Map.of(KEEP_LAST, 0))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "Invalid "
                                + KEEP_LAST
                                + ": tool_result_keep_last_rounds must be at least 1, got 0");
        assertThatThrownBy(
                        () ->
                                ContextManager.defaultPolicy(
                                        new AgentConfiguration(Map.of(KEEP_LAST, 3, STEP, 0))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "Invalid "
                                + STEP
                                + ": tool_result_mask_step_rounds must be at least 1, got 0");
        assertThatThrownBy(
                        () ->
                                ContextManager.defaultPolicy(
                                        new AgentConfiguration(Map.of(KEEP_LAST, 3, STEP, "few"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(STEP + " must be an integer between 1 and 2147483647, got 'few'");
        assertThatThrownBy(
                        () ->
                                ContextManager.defaultPolicy(
                                        new AgentConfiguration(Map.of(KEEP_LAST, "few"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(KEEP_LAST + " must be an integer between 1 and 2147483647, got 'few'");
        // A limit is set and masking is not: both options are named by their keys.
        assertThatThrownBy(
                        () ->
                                ContextManager.defaultPolicy(
                                        new AgentConfiguration(Map.of(KEY, 8000, STEP, 5))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(STEP + " is set without " + KEEP_LAST + ", which switches masking on");
    }

    @Test
    void olderRoundsAreMaskedBeforeTheResultsThatAreKeptAreCut() {
        String result = "a".repeat(500) + "b".repeat(500);
        List<ChatMessage> stored =
                List.of(
                        ChatMessage.user("question"),
                        ChatMessage.assistant(
                                List.of(new ToolCallBlock("call-1", "search", Map.of()))),
                        ChatMessage.tool(ToolResponse.text(result).toResultBlock("call-1")),
                        ChatMessage.assistant(
                                List.of(new ToolCallBlock("call-2", "search", Map.of()))),
                        ChatMessage.tool(ToolResponse.text(result).toResultBlock("call-2")));

        List<ChatMessage> sent =
                ContextManager.apply(
                        stored,
                        ContextManagementPolicy.builder()
                                .toolResultMaxChars(100)
                                .toolResultKeepLastRounds(1)
                                .build());

        // The placeholder tells the size of the stored result, not of a cut one.
        assertThat(text(sent.get(2)))
                .isEqualTo("[Tool result omitted by context management: 1000 characters]");
        assertThat(text(sent.get(4)))
                .isEqualTo(
                        "a".repeat(33) + "\n...[935 characters truncated]...\n" + "b".repeat(32));
        assertThat(text(stored.get(2))).isEqualTo(result);
    }

    @Test
    void aPolicyIsAppliedToWhatIsSentAndNotToTheStoredMessages() {
        String result = "a".repeat(500) + "b".repeat(500);
        List<ChatMessage> stored =
                List.of(
                        ChatMessage.user("question"),
                        ChatMessage.assistant(
                                List.of(new ToolCallBlock("call-1", "search", Map.of()))),
                        ChatMessage.tool(ToolResponse.text(result).toResultBlock("call-1")));

        List<ChatMessage> sent =
                ContextManager.apply(
                        stored, ContextManagementPolicy.builder().toolResultMaxChars(100).build());

        assertThat(text(sent.get(2)))
                .isEqualTo(
                        "a".repeat(33) + "\n...[935 characters truncated]...\n" + "b".repeat(32));
        assertThat(text(stored.get(2))).isEqualTo(result);
        assertThat(ContextManager.apply(stored, ContextManagementPolicy.disabled()))
                .isSameAs(stored);
    }

    private static String text(ChatMessage toolMessage) {
        return ((ToolResultBlock) toolMessage.getBlocks().get(0)).getText();
    }
}
