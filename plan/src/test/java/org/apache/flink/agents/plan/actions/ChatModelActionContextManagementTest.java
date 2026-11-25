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

package org.apache.flink.agents.plan.actions;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.agents.ReActLoopBudget;
import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.ChatFixtures;
import org.apache.flink.agents.plan.actions.ChatModelActionRoutingTest.FakeChatModel;
import org.apache.flink.agents.plan.actions.ChatModelActionRoutingTest.FakeRunnerContext;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Tests which {@link ContextManagementPolicy} {@link ChatModelAction} applies to a request: the
 * agent's default policy, or the one the request carries. And what it applies the policy to: the
 * conversation of the request, not the messages a chat model adds from its bound prompt. How a
 * result is cut is covered by {@code ToolResultTruncationTest}.
 */
class ChatModelActionContextManagementTest {

    private static final String CALL_ID = "call-1";

    /** What the tool of the request returns: 1,000 characters. */
    private static final String RESULT = "a".repeat(500) + "b".repeat(500);

    /** {@link #RESULT} as a limit of 100 characters leaves it. */
    private static final String RESULT_CUT_TO_100 =
            "a".repeat(33) + "\n...[935 characters truncated]...\n" + "b".repeat(32);

    /** The messages of every model call, in the order of the calls. */
    private final List<List<ChatMessage>> modelInputs = new ArrayList<>();

    /** A model that asks for the tool on every call. */
    private final BaseChatModelSetup model =
            new FakeChatModel() {
                @Override
                public ChatResult chat(
                        List<ChatMessage> messages,
                        Map<String, Object> promptArgs,
                        Map<String, Object> modelParams) {
                    modelInputs.add(messages);
                    return ChatFixtures.response(
                            "",
                            List.of(
                                    Map.of(
                                            "id",
                                            CALL_ID,
                                            "function",
                                            Map.of("name", "search", "arguments", Map.of()))));
                }
            };

    private final FakeRunnerContext ctx = new FakeRunnerContext(null).register("test-model", model);

    @Test
    void withoutAPolicyAToolResultIsSentInFull() throws Exception {
        assertThat(resultSentAfterTheToolRound(request())).isEqualTo(RESULT);
    }

    @Test
    void theAgentOptionCutsTheResultThatIsSentAndKeepsTheStoredOne() throws Exception {
        limitToolResults(100);
        ChatRequestEvent request = request();

        assertThat(resultSentAfterTheToolRound(request)).isEqualTo(RESULT_CUT_TO_100);
        assertThat(result(storedConversation(request.getId()).get(2))).isEqualTo(RESULT);
    }

    @Test
    void aResultInTheMessagesOfARequestIsCutAndStoredInFull() throws Exception {
        limitToolResults(100);
        // A request that continues a conversation in which a tool was called before.
        ChatRequestEvent request =
                new ChatRequestEvent(
                        "test-model",
                        List.of(
                                ChatMessage.user("question"),
                                calling("call-0", "search"),
                                resultOf("call-0"),
                                ChatMessage.user("and now?")));

        ChatModelAction.processChatRequestOrToolResponse(request, ctx);

        assertThat(result(modelInputs.get(0).get(2))).isEqualTo(RESULT_CUT_TO_100);
        assertThat(result(storedConversation(request.getId()).get(2))).isEqualTo(RESULT);
    }

    @Test
    void aPolicyOnTheRequestReplacesTheAgentOption() throws Exception {
        limitToolResults(100);
        ChatRequestEvent request =
                request()
                        .withContextManagement(
                                ContextManagementPolicy.builder().toolResultMaxChars(500).build());

        // The policy is the request's own on the call that follows the tool round as well.
        assertThat(resultSentAfterTheToolRound(request))
                .isEqualTo(
                        "a".repeat(233) + "\n...[535 characters truncated]...\n" + "b".repeat(232));
    }

    @Test
    void theMessagesOfAnEarlierCallAreSentUnchangedOnTheNextCall() throws Exception {
        limitToolResults(100);
        resultSentAfterTheToolRound(request());

        // A second tool round: the third model call starts with what the second was sent.
        respondToTheToolRequest(ctx.sentEvents.get(1));

        assertThat(modelInputs).hasSize(3);
        assertThat(modelInputs.get(2).subList(0, 3)).isEqualTo(modelInputs.get(1));
    }

    @Test
    void aRequestCanSwitchTruncationOff() throws Exception {
        limitToolResults(100);
        ChatRequestEvent request =
                request().withContextManagement(ContextManagementPolicy.disabled());

        assertThat(resultSentAfterTheToolRound(request)).isEqualTo(RESULT);
    }

    @Test
    void theClosingTurnOfALoopBudgetIsSentTheCutResult() throws Exception {
        limitToolResults(100);

        // One turn: the call after the tool round is the closing turn of the budget.
        assertThat(resultSentAfterTheToolRound(requestWithALoopBudget()))
                .isEqualTo(RESULT_CUT_TO_100);
        // The conversation, and the instruction to answer that the closing turn adds.
        assertThat(modelInputs.get(1)).hasSize(4);
    }

    @Test
    void aRequestWhosePolicyIsMalformedFailsBeforeItStarts() throws Exception {
        ChatRequestEvent request = requestWithALoopBudget();
        request.setAttr("context_management", Map.of("tool_result_max_chars", 50));

        assertThatThrownBy(() -> ChatModelAction.processChatRequestOrToolResponse(request, ctx))
                .isInstanceOf(IllegalArgumentException.class);
        // Nothing of the request was started: no state of its budget, no model call.
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                .isNull();
        assertThat(modelInputs).isEmpty();
    }

    @Test
    void theMessagesOfABoundPromptAreSentAsThePromptRendersThem() throws Exception {
        limitToolResults(100);
        // The prompt shows the model a tool round and ends with the call that loads a skill. The
        // request starts with the result of that call and holds a tool round of its own.
        PromptModel promptModel =
                new PromptModel(
                        Prompt.fromMessages(
                                List.of(
                                        ChatMessage.system("Answer from the search results."),
                                        calling("prompt-call", "search"),
                                        resultOf("prompt-call"),
                                        calling("skill-call", "load_skill"))));
        ctx.register("prompt-model", promptModel);

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "prompt-model",
                        List.of(
                                resultOf("skill-call"),
                                ChatMessage.user("question"),
                                calling("call-0", "search"),
                                resultOf("call-0"))),
                ctx);

        // In full: the result of the prompt, and the instructions of the skill, whose call the
        // action does not see. Cut: the result of the request's own tool round.
        assertThat(promptModel.sent).hasSize(8);
        assertThat(result(promptModel.sent.get(2))).isEqualTo(RESULT);
        assertThat(result(promptModel.sent.get(4))).isEqualTo(RESULT);
        assertThat(result(promptModel.sent.get(7))).isEqualTo(RESULT_CUT_TO_100);
    }

    private void limitToolResults(int maxChars) {
        ((AgentConfiguration) ctx.getConfig())
                .set(AgentExecutionOptions.CONTEXT_MANAGEMENT_TOOL_RESULTS_MAX_CHARS, maxChars);
    }

    private static ChatRequestEvent request() {
        return new ChatRequestEvent("test-model", List.of(ChatMessage.user("question")));
    }

    /** A request whose loop budget admits one turn. */
    private static ChatRequestEvent requestWithALoopBudget() {
        return new ChatRequestEvent(
                "test-model",
                List.of(ChatMessage.user("question")),
                null,
                null,
                null,
                ReActLoopBudget.builder().maxTurns(1).build());
    }

    private static ChatMessage calling(String callId, String tool) {
        return ChatMessage.assistant(List.of(new ToolCallBlock(callId, tool, Map.of())));
    }

    /** A tool message that answers the call with {@link #RESULT}. */
    private static ChatMessage resultOf(String callId) {
        return ChatMessage.tool(ToolResponse.text(RESULT).toResultBlock(callId));
    }

    /**
     * Runs a request through its first model call and the tool round that call asks for, and
     * returns the tool result as the second model call is sent it.
     */
    private String resultSentAfterTheToolRound(ChatRequestEvent request) throws Exception {
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        respondToTheToolRequest(ctx.sentEvents.get(0));

        assertThat(modelInputs).hasSize(2);
        // The user message, the assistant message with the tool call, the tool result.
        return result(modelInputs.get(1).get(2));
    }

    /** Answers the tool request the action sent with {@link #RESULT}. */
    private void respondToTheToolRequest(Event toolRequest) throws Exception {
        ChatModelAction.processChatRequestOrToolResponse(
                new ToolResponseEvent(
                        ToolRequestEvent.fromEvent(toolRequest).getId(),
                        Map.of(CALL_ID, ToolResponse.text(RESULT)),
                        Map.of(CALL_ID, true),
                        Map.of()),
                ctx);
    }

    /** The conversation the action keeps for a request while its tool loop runs. */
    @SuppressWarnings("unchecked")
    private List<ChatMessage> storedConversation(UUID requestId) throws Exception {
        return ((Map<UUID, List<ChatMessage>>)
                        ctx.getSensoryMemory().get("_TOOL_CALL_CONTEXT").getValue())
                .get(requestId);
    }

    private static String result(ChatMessage toolMessage) {
        return ((ToolResultBlock) toolMessage.getBlocks().get(0)).getText();
    }

    /**
     * A chat model that binds a prompt and prepares its request as a real one does, where the model
     * of the other tests is handed the messages of the action. It records what it sends.
     */
    private static final class PromptModel extends BaseChatModelSetup {
        List<ChatMessage> sent;

        PromptModel(Prompt prompt) {
            super(new ResourceDescriptor("fake", Map.of("prompt", prompt)), null);
            this.connection = mock(BaseChatModelConnection.class);
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages,
                List<Tool> tools,
                Map<String, Object> modelParams,
                Object outputSchema) {
            sent = messages;
            return ChatFixtures.response("done");
        }
    }
}
