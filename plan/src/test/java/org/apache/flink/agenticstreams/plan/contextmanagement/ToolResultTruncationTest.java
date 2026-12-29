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
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests for {@link ToolResultTruncation}. */
class ToolResultTruncationTest {

    /** 1,000 characters: the first half and the second half can be told apart. */
    private static final String LONG = "a".repeat(500) + "b".repeat(500);

    /**
     * {@link #LONG} under a limit of 100. The marker for 1,000 characters has 35, which leaves 65
     * of the result: 33 from its beginning and 32 from its end.
     */
    private static final String LONG_CUT_TO_100 =
            "a".repeat(33) + "\n...[935 characters truncated]...\n" + "b".repeat(32);

    @Test
    void aResultWithinTheLimitIsSentAsItIs() {
        List<ChatMessage> messages =
                List.of(ChatMessage.user("question"), calling("c1", "search"), result("c1", LONG));

        assertThat(ToolResultTruncation.apply(messages, limit(1000)).get(2))
                .isSameAs(messages.get(2));
        assertThat(ToolResultTruncation.apply(messages, ContextManagementPolicy.disabled()))
                .isSameAs(messages);
    }

    @Test
    void aLongResultKeepsItsBeginningAndItsEndAroundAMarker() {
        List<ChatMessage> messages =
                List.of(ChatMessage.user("question"), calling("c1", "search"), result("c1", LONG));

        List<ChatMessage> sent = ToolResultTruncation.apply(messages, limit(100));

        assertThat(text(sent.get(2))).isEqualTo(LONG_CUT_TO_100).hasSizeLessThanOrEqualTo(100);
        // Every other message is the stored one, and the stored result is not changed.
        assertThat(sent.get(0)).isSameAs(messages.get(0));
        assertThat(sent.get(1)).isSameAs(messages.get(1));
        assertThat(text(messages.get(2))).isEqualTo(LONG);
    }

    @Test
    void aCutResultIsNeverLongerThanTheLimitAndLeavesOutWhatItsMarkerSays() {
        for (int limit : new int[] {100, 101, 999, 1000}) {
            for (int total = limit + 1; total <= limit + 1200; total += 7) {
                String sent = cutTo(limit, "x".repeat(total));

                // The limit is used up, except where the count in the marker has fewer digits
                // than the size of the result.
                assertThat(sent.length()).isBetween(limit - 2, limit);
                int kept = sent.replaceAll("[^x]", "").length();
                assertThat(sent)
                        .contains("\n...[" + (total - kept) + " characters truncated]...\n");
            }
        }
    }

    @Test
    void everyLongResultOfTheMessagesIsCut() {
        List<ChatMessage> messages =
                List.of(
                        calling("c1", "search"),
                        result("c1", LONG),
                        calling("c2", "search"),
                        result("c2", "short"),
                        calling("c3", "lookup"),
                        result("c3", LONG));

        List<ChatMessage> sent = ToolResultTruncation.apply(messages, limit(100));

        assertThat(text(sent.get(1))).isEqualTo(LONG_CUT_TO_100);
        assertThat(sent.get(3)).isSameAs(messages.get(3));
        assertThat(text(sent.get(5))).isEqualTo(LONG_CUT_TO_100);
    }

    @Test
    void theInstructionsOfASkillAndAResultOfAnUnknownCallAreNotCut() {
        ChatMessage assistant =
                ChatMessage.assistant(
                        List.of(
                                new ToolCallBlock("c1", "load_skill", Map.of("name", "report")),
                                new ToolCallBlock("c2", "search", Map.of())));
        // The call of the first result is not here, in the prompt of the chat model for example.
        // Its tool is not known, so it may be the instructions of a skill.
        List<ChatMessage> messages =
                List.of(result("c0", LONG), assistant, result("c1", LONG), result("c2", LONG));

        List<ChatMessage> sent = ToolResultTruncation.apply(messages, limit(100));

        assertThat(sent.get(0)).isSameAs(messages.get(0));
        assertThat(sent.get(2)).isSameAs(messages.get(2));
        assertThat(text(sent.get(3))).isEqualTo(LONG_CUT_TO_100);
    }

    @Test
    void aCutResultKeepsItsCallIdItsErrorFlagAndItsMetadata() {
        ToolResultBlock failed =
                new ToolResultBlock("c1", List.of(new TextBlock(LONG)), true, Map.of("tool", "x"));

        ToolResultBlock sent =
                resultBlock(
                        ToolResultTruncation.apply(
                                        List.of(calling("c1", "search"), ChatMessage.tool(failed)),
                                        limit(100))
                                .get(1));

        assertThat(sent.getText()).isEqualTo(LONG_CUT_TO_100);
        assertThat(sent.getCallId()).isEqualTo("c1");
        assertThat(sent.isError()).isTrue();
        assertThat(sent.getMetadata()).containsExactly(Map.entry("tool", "x"));
    }

    @Test
    void charactersAreCountedAsCodePoints() {
        // Each of these characters takes two chars of a Java string.
        String grinning = "😀";
        String text = grinning.repeat(300);

        // 300 fits a limit of 300 characters although the string has 600 chars.
        assertThat(cutTo(300, text)).isEqualTo(text);
        // The marker for 300 characters has 34, which leaves 66: 33 from each end.
        assertThat(cutTo(100, text))
                .isEqualTo(
                        grinning.repeat(33)
                                + "\n...[234 characters truncated]...\n"
                                + grinning.repeat(33));
    }

    @Test
    void textInTwoBlocksIsCutLikeTheSameTextInOne() {
        String text = "a".repeat(150) + "b".repeat(150);
        // Wherever the text is split: in the kept beginning, in the part left out, in the end.
        for (int split = 0; split <= text.length(); split++) {
            ToolResultBlock result =
                    new ToolResultBlock(
                            "c1",
                            List.of(
                                    new TextBlock(text.substring(0, split)),
                                    new TextBlock(text.substring(split))),
                            false);

            List<ChatMessage> sent =
                    ToolResultTruncation.apply(
                            List.of(calling("c1", "search"), ChatMessage.tool(result)), limit(100));

            assertThat(text(sent.get(1))).isEqualTo(cutTo(100, text));
        }
    }

    @Test
    void textBlocksKeepTheirMetadata() {
        TextBlock unchanged = new TextBlock("end", Map.of("tag", "unchanged"));
        ToolResultBlock result =
                new ToolResultBlock(
                        "c1", List.of(new TextBlock(LONG, Map.of("tag", "cut")), unchanged), false);

        List<DataContentBlock> sent =
                resultBlock(
                                ToolResultTruncation.apply(
                                                List.of(
                                                        calling("c1", "search"),
                                                        ChatMessage.tool(result)),
                                                limit(100))
                                        .get(1))
                        .getBlocks();

        assertThat(sent).hasSize(2);
        assertThat(sent.get(0).getMetadata()).isEqualTo(Map.of("tag", "cut"));
        assertThat(sent.get(1)).isSameAs(unchanged);
    }

    @Test
    void anImageInAResultStaysWhereItIs() {
        ImageBlock image = ImageBlock.fromBase64("image/png", "aGk=");
        ToolResultBlock result =
                new ToolResultBlock(
                        "c1",
                        List.of(
                                new TextBlock("a".repeat(500)),
                                image,
                                new TextBlock("left out"),
                                new TextBlock("b".repeat(492))),
                        false);

        List<DataContentBlock> sent =
                resultBlock(
                                ToolResultTruncation.apply(
                                                List.of(
                                                        calling("c1", "screenshot"),
                                                        ChatMessage.tool(result)),
                                                limit(100))
                                        .get(1))
                        .getBlocks();

        // Only the text counts and is cut: the marker follows the kept beginning, and a text
        // block that lies in the part that is left out is not sent.
        assertThat(sent)
                .containsExactly(
                        new TextBlock("a".repeat(33) + "\n...[935 characters truncated]...\n"),
                        image,
                        new TextBlock("b".repeat(32)));
    }

    @Test
    void aNullMessageIsLeftForTheModelCallToReport() {
        List<ChatMessage> messages =
                new ArrayList<>(Arrays.asList(calling("c1", "search"), null, result("c1", LONG)));

        List<ChatMessage> sent = ToolResultTruncation.apply(messages, limit(100));

        assertThat(sent.get(1)).isNull();
        assertThat(text(sent.get(2))).isEqualTo(LONG_CUT_TO_100);
    }

    /** The text of a result of the {@code search} tool as a limit leaves it. */
    private static String cutTo(int maxChars, String text) {
        return text(
                ToolResultTruncation.apply(
                                List.of(calling("c1", "search"), result("c1", text)),
                                limit(maxChars))
                        .get(1));
    }

    private static ContextManagementPolicy limit(int maxChars) {
        return ContextManagementPolicy.builder().toolResultMaxChars(maxChars).build();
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
