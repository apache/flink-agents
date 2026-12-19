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
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests for {@link ToolResultMasking}. */
class ToolResultMaskingTest {

    /** What a tool returns: 1,000 characters. */
    private static final String RESULT = "x".repeat(1000);

    /** What stands for {@link #RESULT} when it is masked. */
    private static final String MASKED =
            "[Tool result omitted by context management: 1000 characters]";

    @Test
    void withoutMaskingTheMessagesAreSentAsTheyAre() {
        List<ChatMessage> messages = rounds(5);

        assertThat(ToolResultMasking.apply(messages, ContextManagementPolicy.disabled()))
                .isSameAs(messages);
        // A limit on a tool result does not mask.
        assertThat(
                        ToolResultMasking.apply(
                                messages,
                                ContextManagementPolicy.builder().toolResultMaxChars(100).build()))
                .isSameAs(messages);
        // No round is older than the last five.
        assertThat(ToolResultMasking.apply(messages, keepLast(5))).isSameAs(messages);
    }

    @Test
    void theLastRoundsKeepTheirResultsAndOlderRoundsGetPlaceholders() {
        List<ChatMessage> messages = rounds(5);

        List<ChatMessage> sent = ToolResultMasking.apply(messages, keepLast(2));

        assertThat(results(sent)).containsExactly(MASKED, MASKED, MASKED, RESULT, RESULT);
        // Every message but a masked result is the stored one, and no stored result is changed.
        for (int i = 0; i < messages.size(); i++) {
            if (i > 6 || messages.get(i).getRole() != MessageRole.TOOL) {
                assertThat(sent.get(i)).isSameAs(messages.get(i));
            }
        }
        assertThat(results(messages)).containsOnly(RESULT);
    }

    @Test
    void aRoundIsOneMessageThatCallsToolsWithAllItsResults() {
        List<ChatMessage> messages =
                List.of(
                        ChatMessage.assistant(
                                List.of(
                                        new ToolCallBlock("c1", "search", Map.of()),
                                        new ToolCallBlock("c2", "lookup", Map.of()))),
                        result("c1", RESULT),
                        result("c2", RESULT),
                        calling("c3", "search"),
                        result("c3", RESULT));

        // Two rounds, not three calls.
        assertThat(ToolResultMasking.apply(messages, keepLast(2))).isSameAs(messages);
        assertThat(results(ToolResultMasking.apply(messages, keepLast(1))))
                .containsExactly(MASKED, MASKED, RESULT);
    }

    @Test
    void aMessageThatCallsNoToolIsNotARound() {
        List<ChatMessage> messages =
                List.of(
                        ChatMessage.user("question"),
                        calling("c1", "search"),
                        result("c1", RESULT),
                        ChatMessage.assistant("answer"),
                        ChatMessage.user("and now?"),
                        calling("c2", "search"),
                        result("c2", RESULT));

        // Two rounds, whatever else was said between them.
        assertThat(ToolResultMasking.apply(messages, keepLast(2))).isSameAs(messages);
        assertThat(results(ToolResultMasking.apply(messages, keepLast(1))))
                .containsExactly(MASKED, RESULT);
    }

    @Test
    void aResultIsOfTheRoundThatCalledItWhereverItStands() {
        List<ChatMessage> messages =
                List.of(
                        calling("c1", "search"),
                        calling("c2", "search"),
                        result("c2", RESULT),
                        result("c1", RESULT));

        assertThat(results(ToolResultMasking.apply(messages, keepLast(1))))
                .containsExactly(RESULT, MASKED);
    }

    @Test
    void roundsAreMaskedAStepAtATime() {
        ContextManagementPolicy policy =
                ContextManagementPolicy.builder()
                        .toolResultKeepLastRounds(2)
                        .toolResultMaskStepRounds(3)
                        .build();

        // How many of one to ten rounds are masked: three more whenever three are older than
        // the last two.
        int[] masked = {0, 0, 0, 0, 3, 3, 3, 6, 6, 6};
        for (int rounds = 1; rounds <= 10; rounds++) {
            List<String> expected = new ArrayList<>();
            expected.addAll(Collections.nCopies(masked[rounds - 1], MASKED));
            expected.addAll(Collections.nCopies(rounds - masked[rounds - 1], RESULT));

            assertThat(results(ToolResultMasking.apply(rounds(rounds), policy)))
                    .isEqualTo(expected);
        }
    }

    @Test
    void betweenTwoStepsAModelCallIsSentTheMessagesOfTheCallBeforeIt() {
        ContextManagementPolicy policy =
                ContextManagementPolicy.builder()
                        .toolResultKeepLastRounds(2)
                        .toolResultMaskStepRounds(3)
                        .build();
        List<ChatMessage> afterFiveRounds = ToolResultMasking.apply(rounds(5), policy);

        // The calls after rounds six and seven start with what the call after round five was
        // sent. The call after round eight does not: three more rounds were masked.
        for (int rounds = 6; rounds <= 7; rounds++) {
            assertThat(ToolResultMasking.apply(rounds(rounds), policy).subList(0, 11))
                    .isEqualTo(afterFiveRounds);
        }
        assertThat(ToolResultMasking.apply(rounds(8), policy).subList(0, 11))
                .isNotEqualTo(afterFiveRounds);
    }

    @Test
    void aPlaceholderTellsHowMuchWasLeftOutAndWhetherTheCallFailed() {
        ImageBlock image = ImageBlock.fromBase64("image/png", "aGk=");

        assertThat(masked(new ToolResultBlock("c1", List.of(new TextBlock("x".repeat(59))), false)))
                .isEqualTo("[Tool result omitted by context management: 59 characters]");
        assertThat(masked(new ToolResultBlock("c1", List.of(new TextBlock(RESULT)), true)))
                .isEqualTo("[Failed tool result omitted by context management: 1000 characters]");
        // An image or a document is left out with the text, and counted.
        ToolResultBlock withImage =
                new ToolResultBlock("c1", List.of(new TextBlock("a"), image), false);
        assertThat(resultBlock(maskedMessage(withImage)).getBlocks())
                .containsExactly(
                        new TextBlock(
                                "[Tool result omitted by context management: 1 character,"
                                        + " 1 media block]"));
        assertThat(masked(new ToolResultBlock("c1", List.of(image, image), false)))
                .isEqualTo(
                        "[Tool result omitted by context management: 0 characters, 2 media blocks]");
    }

    @Test
    void aTextThatIsNotLongerThanItsPlaceholderIsSentAsItIs() {
        // The placeholder for 58 characters has 58.
        List<ChatMessage> messages =
                List.of(
                        calling("c1", "search"),
                        result("c1", "x".repeat(58)),
                        calling("c2", "search"),
                        result("c2", RESULT));

        assertThat(ToolResultMasking.apply(messages, keepLast(1)).get(1)).isSameAs(messages.get(1));
    }

    @Test
    void aMaskedResultKeepsItsCallIdItsErrorFlagAndItsMetadata() {
        ToolResultBlock failed =
                new ToolResultBlock(
                        "c1", List.of(new TextBlock(RESULT)), true, Map.of("tool", "x"));

        ToolResultBlock sent = resultBlock(maskedMessage(failed));

        assertThat(sent.getCallId()).isEqualTo("c1");
        assertThat(sent.isError()).isTrue();
        assertThat(sent.getMetadata()).containsExactly(Map.entry("tool", "x"));
    }

    @Test
    void theInstructionsOfASkillAndAResultOfAnUnknownCallAreNotMasked() {
        ChatMessage assistant =
                ChatMessage.assistant(
                        List.of(
                                new ToolCallBlock("c1", "load_skill", Map.of("name", "report")),
                                new ToolCallBlock("c2", "search", Map.of())));
        // The call of the first result is not here, in the prompt of the chat model for example.
        // Its tool is not known, so it may be the instructions of a skill.
        List<ChatMessage> messages =
                List.of(
                        result("c0", RESULT),
                        assistant,
                        result("c1", RESULT),
                        result("c2", RESULT),
                        calling("c3", "search"),
                        result("c3", RESULT));

        List<ChatMessage> sent = ToolResultMasking.apply(messages, keepLast(1));

        assertThat(sent.get(0)).isSameAs(messages.get(0));
        assertThat(sent.get(2)).isSameAs(messages.get(2));
        assertThat(text(sent.get(3))).isEqualTo(MASKED);
        assertThat(sent.get(5)).isSameAs(messages.get(5));
    }

    @Test
    void aRoundWhoseResultsAreNotMaskedStillCounts() {
        List<ChatMessage> messages =
                List.of(
                        calling("c1", "search"),
                        result("c1", RESULT),
                        calling("c2", "load_skill"),
                        result("c2", RESULT),
                        calling("c3", "search"),
                        result("c3", "short"));

        // The rounds of the skill and of the short result are the last two.
        assertThat(results(ToolResultMasking.apply(messages, keepLast(2))))
                .containsExactly(MASKED, RESULT, "short");
        assertThat(results(ToolResultMasking.apply(messages, keepLast(1))))
                .containsExactly(MASKED, RESULT, "short");
    }

    @Test
    void aCallIdThatALaterRoundUsesAgainIsOfThatRound() {
        List<ChatMessage> messages =
                List.of(
                        calling("c1", "search"),
                        result("c1", RESULT),
                        calling("c1", "search"),
                        result("c1", RESULT));

        assertThat(results(ToolResultMasking.apply(messages, keepLast(1))))
                .containsExactly(MASKED, RESULT);
    }

    @Test
    void charactersAreCountedAsCodePoints() {
        // Each of these characters takes two chars of a Java string.
        String grinning = "😀";

        assertThat(
                        masked(
                                new ToolResultBlock(
                                        "c1", List.of(new TextBlock(grinning.repeat(300))), false)))
                .isEqualTo("[Tool result omitted by context management: 300 characters]");
        // 58 characters in 116 chars: not longer than the placeholder.
        ToolResultBlock short58 =
                new ToolResultBlock("c1", List.of(new TextBlock(grinning.repeat(58))), false);
        assertThat(resultBlock(maskedMessage(short58))).isSameAs(short58);
    }

    @Test
    void aNullMessageIsLeftForTheModelCallToReport() {
        List<ChatMessage> messages =
                new ArrayList<>(
                        Arrays.asList(
                                calling("c1", "search"),
                                null,
                                result("c1", RESULT),
                                calling("c2", "search"),
                                result("c2", RESULT)));

        List<ChatMessage> sent = ToolResultMasking.apply(messages, keepLast(1));

        assertThat(sent.get(1)).isNull();
        assertThat(text(sent.get(2))).isEqualTo(MASKED);
        assertThat(sent.get(4)).isSameAs(messages.get(4));
    }

    @Test
    void truncationLeavesAPlaceholderAsItIsAndCutsTheResultsThatAreKept() {
        ContextManagementPolicy policy =
                ContextManagementPolicy.builder()
                        .toolResultMaxChars(100)
                        .toolResultKeepLastRounds(1)
                        .build();

        List<ChatMessage> sent = ContextManager.apply(rounds(2), policy);

        assertThat(results(sent))
                .containsExactly(
                        MASKED,
                        "x".repeat(33) + "\n...[935 characters truncated]...\n" + "x".repeat(32));
        // No placeholder is longer than the smallest limit, so none is ever cut.
        assertThat(ToolResultMasking.placeholder(Integer.MAX_VALUE, Integer.MAX_VALUE, true))
                .hasSizeLessThanOrEqualTo(ContextManagementPolicy.MIN_TOOL_RESULT_MAX_CHARS);
    }

    /** A question and that many rounds, each a call of a tool and its {@link #RESULT}. */
    private static List<ChatMessage> rounds(int count) {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.user("question"));
        for (int round = 1; round <= count; round++) {
            messages.add(calling("c" + round, "search"));
            messages.add(result("c" + round, RESULT));
        }
        return messages;
    }

    /** The text of every tool result of the messages, in their order. */
    private static List<String> results(List<ChatMessage> messages) {
        return messages.stream()
                .filter(message -> message.getRole() == MessageRole.TOOL)
                .map(ToolResultMaskingTest::text)
                .collect(Collectors.toList());
    }

    /** The text of a result as it is sent once a later round is the only one kept. */
    private static String masked(ToolResultBlock result) {
        return text(maskedMessage(result));
    }

    /** The message of a result as it is sent once a later round is the only one kept. */
    private static ChatMessage maskedMessage(ToolResultBlock result) {
        return ToolResultMasking.apply(
                        List.of(
                                calling(result.getCallId(), "search"),
                                ChatMessage.tool(result),
                                calling("later", "search"),
                                result("later", RESULT)),
                        keepLast(1))
                .get(1);
    }

    private static ContextManagementPolicy keepLast(int rounds) {
        return ContextManagementPolicy.builder().toolResultKeepLastRounds(rounds).build();
    }

    private static ChatMessage calling(String callId, String tool) {
        return ChatMessage.assistant(List.of(new ToolCallBlock(callId, tool, Map.of())));
    }

    private static ChatMessage result(String callId, String text) {
        return ChatMessage.tool(new ToolResultBlock(callId, List.of(new TextBlock(text)), false));
    }

    private static ToolResultBlock resultBlock(ChatMessage toolMessage) {
        return (ToolResultBlock) toolMessage.getBlocks().get(0);
    }

    private static String text(ChatMessage toolMessage) {
        return resultBlock(toolMessage).getText();
    }
}
