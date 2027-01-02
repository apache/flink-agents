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

package org.apache.flink.agenticstreams.runtime.context;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.agents.OutputSchema;
import org.apache.flink.agenticstreams.api.chat.contextmanagement.ContextManagementOptions;
import org.apache.flink.agenticstreams.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.context.MemoryUpdate;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.event.ToolRequestEvent;
import org.apache.flink.agenticstreams.api.event.ToolResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.actions.ChatModelAction;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agenticstreams.runtime.memory.CachedMemoryStore;
import org.apache.flink.agenticstreams.runtime.memory.ForTestMemoryMapState;
import org.apache.flink.agenticstreams.runtime.memory.KeyedMemory;
import org.apache.flink.agenticstreams.runtime.memory.MemoryObjectImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The chat tool-round parks the request context in sensory memory. Restoring that {@link
 * MemoryUpdate} through {@link ActionStateSerde} and replaying it must still echo the original
 * context on the final chat response, and must still apply the request's own {@link
 * ContextManagementPolicy} to the model call that follows.
 */
class ChatModelActionContextRecoveryTest {

    private static final String TOOL_CALL_CONTEXT = "_TOOL_CALL_CONTEXT";

    /** What the tool returns after the recovery: 1,000 characters. */
    private static final String RESULT = "a".repeat(500) + "b".repeat(500);

    /** {@link #RESULT} as a limit of 500 characters leaves it. */
    private static final String RESULT_CUT_TO_500 =
            "a".repeat(233) + "\n...[535 characters truncated]...\n" + "b".repeat(232);

    /** The tool result as the model call after the recovery was sent it. */
    private String sentResult;

    /** The tool result in the stored conversation at the time of that model call. */
    private String storedResult;

    @Test
    void restoredToolRequestMemoryKeepsTheOriginalRequestContext() throws Exception {
        // The agent declares no policy, so only the restored policy of the request can cut.
        runThroughRecovery(ContextManagementPolicy.builder().toolResultMaxChars(500).build(), null);

        assertThat(sentResult).isEqualTo(RESULT_CUT_TO_500);
        assertThat(storedResult).isEqualTo(RESULT);
    }

    @Test
    void aRestoredDisabledPolicyStillSwitchesTheAgentPolicyOff() throws Exception {
        // The agent's policy would cut the result. A request that lost its disabled policy in the
        // recovery would fall back to it.
        runThroughRecovery(ContextManagementPolicy.disabled(), 500);

        assertThat(sentResult).isEqualTo(RESULT);
        assertThat(storedResult).isEqualTo(RESULT);
    }

    @Test
    void replaysChatRequestWithPojoSchema() throws Exception {
        assertThat(processReplayedRequest(Quantity.class))
                .isInstanceOf(Quantity.class)
                .extracting("qty")
                .isEqualTo(7);
    }

    @Test
    void replaysChatRequestWithRowSchema() throws Exception {
        OutputSchema schema =
                new OutputSchema(
                        new RowTypeInfo(
                                new TypeInformation<?>[] {Types.INT}, new String[] {"qty"}));
        Row result = (Row) processReplayedRequest(schema);
        assertThat(result.getField("qty")).isEqualTo(7);
    }

    public static class Quantity {
        public int qty;
    }

    private static Object processReplayedRequest(Object schema) throws Exception {
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")))
                        .withOutputSchema(schema);
        ActionState state = new ActionState(new InputEvent("input"));
        state.addEvent(request);
        ActionState restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));
        Object live = processRequest(request);
        Object replayed =
                processRequest(ChatRequestEvent.fromEvent(restored.getOutputEvents().get(0)));
        assertThat(replayed).usingRecursiveComparison().isEqualTo(live);
        return replayed;
    }

    private static Object processRequest(ChatRequestEvent request) throws Exception {
        List<Event> sentEvents = new ArrayList<>();
        RunnerContext ctx = context(newMemory(new ArrayList<>()), sentEvents, null);
        BaseChatModelSetup chatModel = mock(BaseChatModelSetup.class);
        when(ctx.getResource(anyString(), eq(ResourceType.CHAT_MODEL))).thenReturn(chatModel);
        when(chatModel.renderPrompt(any(), any())).thenCallRealMethod();
        when(chatModel.chat(
                        argThat(
                                r ->
                                        r.getMessages().equals(request.getMessages())
                                                && r.getSchemaInstruction().contains("qty"))))
                .thenReturn(new ChatResult(ChatMessage.assistant("{\"qty\":7}")));

        ChatModelAction.processChatRequestOrToolResponse(request, ctx);

        ChatResponseEvent response = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(response.getRequestId()).isEqualTo(request.getId());
        assertThat(response.getResponse().getText()).isEqualTo("{\"qty\":7}");
        return response.getStructuredOutput();
    }

    /**
     * Runs a request with {@code requestPolicy} up to its tool request, restores the action state
     * from its serialized form, and answers the tool request with {@link #RESULT} on the restored
     * memory.
     */
    private void runThroughRecovery(
            ContextManagementPolicy requestPolicy, Integer agentToolResultMaxChars)
            throws Exception {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("task", "summary");
        context.put("item_id", "42");
        List<String> tags = new ArrayList<>();
        tags.add("a");
        context.put("tags", tags);

        List<Event> sentEvents = new ArrayList<>();
        List<MemoryUpdate> updates = new ArrayList<>();
        MemoryObject sensory = newMemory(updates);
        RunnerContext ctx = context(sensory, sentEvents, agentToolResultMaxChars);
        ChatRequestEvent request =
                new ChatRequestEvent("test-model", List.of(ChatMessage.user("hi")))
                        .withUserContext(context)
                        .withContextManagement(requestPolicy);
        BaseChatModelSetup chatModel = mock(BaseChatModelSetup.class);
        when(ctx.getResource(anyString(), eq(ResourceType.CHAT_MODEL))).thenReturn(chatModel);
        when(chatModel.chat(any()))
                .thenReturn(
                        new ChatResult(
                                ChatMessage.assistant(
                                        List.of(
                                                new ToolCallBlock(
                                                        "call-1", "lookup", Map.of("x", 1))))))
                .thenAnswer(
                        invocation -> {
                            // The user message, the assistant message with the tool call, the
                            // tool result.
                            List<ChatMessage> sent =
                                    invocation.<ChatRequest>getArgument(0).getMessages();
                            sentResult = result(sent.get(2));
                            storedResult =
                                    result(
                                            storedConversation(
                                                            ctx.getSensoryMemory(), request.getId())
                                                    .get(2));
                            return new ChatResult(ChatMessage.assistant("done"));
                        });

        ChatModelAction.processChatRequestOrToolResponse(request, ctx);

        ToolRequestEvent toolRequest = ToolRequestEvent.fromEvent(sentEvents.get(0));
        assertThat(toolRequest.getUserContext()).isNull();
        Object liveParked = sensory.get(TOOL_CALL_CONTEXT).getValue();

        ActionState state = new ActionState(request);
        for (MemoryUpdate update : updates) {
            state.addSensoryMemoryUpdate(update);
        }
        state.addEvent(toolRequest);
        ActionState restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));

        MemoryUpdate parked =
                restored.getSensoryMemoryUpdates().stream()
                        .filter(update -> TOOL_CALL_CONTEXT.equals(update.getPath()))
                        .reduce((first, second) -> second)
                        .orElseThrow();
        assertThat(parked.getValue()).isEqualTo(liveParked);
        assertThat(parked.getValue()).isNotSameAs(liveParked);
        // The request's policy is restored as the policy it was parked as.
        Map<?, ?> parkedContext = (Map<?, ?>) parked.getValue();
        assertThat(((Map<?, ?>) parkedContext.get(request.getId())).get("context_management"))
                .isEqualTo(requestPolicy)
                .isNotSameAs(requestPolicy);
        // So is the policy on the restored request event.
        assertThat(((ChatRequestEvent) restored.getTaskEvent()).getContextManagement())
                .isEqualTo(requestPolicy);

        var restoredMemory = new KeyedMemory(new ForTestMemoryMapState<>());
        restoredMemory.prepare(restored.getSensoryMemoryUpdates()).run();
        MemoryObject recovered =
                new MemoryObjectImpl(
                        MemoryObject.MemoryType.SENSORY,
                        restoredMemory.newView(),
                        MemoryObjectImpl.ROOT_KEY,
                        new ArrayList<>());
        when(ctx.getSensoryMemory()).thenReturn(recovered);
        sentEvents.clear();

        ToolRequestEvent restoredTool =
                ToolRequestEvent.fromEvent(restored.getOutputEvents().get(0));
        assertThat(restoredTool.getId()).isEqualTo(toolRequest.getId());
        // The ID is read from the restored event, as a UUID rather than its JSON string.
        assertThat(toolRequest.getChatRequestId()).isEqualTo(request.getId());
        assertThat(restoredTool.getChatRequestId()).isEqualTo(request.getId());
        assertThat(restoredTool.getAttr("chat_request_id")).isInstanceOf(UUID.class);
        ChatModelAction.processChatRequestOrToolResponse(
                new ToolResponseEvent(
                                restoredTool.getId(),
                                List.of(ToolResponse.text(RESULT).withCall("call-1", "tool")))
                        .withChatRequestId(restoredTool.getChatRequestId()),
                ctx);

        ChatResponseEvent response = ChatResponseEvent.fromEvent(sentEvents.get(0));
        assertThat(response.getRequestId()).isEqualTo(request.getId());
        assertThat(response.getResponse().getText()).isEqualTo("done");
        assertThat(response.getUserContext()).isEqualTo(context);
        assertThat(response.getUserContext()).isNotSameAs(context);
    }

    /** The conversation the action keeps for a request while its tool loop runs. */
    @SuppressWarnings("unchecked")
    private static List<ChatMessage> storedConversation(MemoryObject sensory, UUID requestId)
            throws Exception {
        return (List<ChatMessage>)
                ((Map<UUID, Map<String, Object>>) sensory.get(TOOL_CALL_CONTEXT).getValue())
                        .get(requestId)
                        .get("messages");
    }

    private static String result(ChatMessage toolMessage) {
        return ((ToolResultBlock) toolMessage.getBlocks().get(0)).getText();
    }

    private static MemoryObject newMemory(List<MemoryUpdate> updates) throws Exception {
        return new MemoryObjectImpl(
                MemoryObject.MemoryType.SENSORY,
                new CachedMemoryStore(new ForTestMemoryMapState<>()),
                MemoryObjectImpl.ROOT_KEY,
                updates);
    }

    private static RunnerContext context(
            MemoryObject sensory, List<Event> sentEvents, Integer agentToolResultMaxChars)
            throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.MODEL_MAX_RETRIES, 0);
        config.set(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, Duration.ZERO);
        config.set(AgentExecutionOptions.CHAT_ASYNC, false);
        if (agentToolResultMaxChars != null) {
            config.set(ContextManagementOptions.TOOL_RESULTS_MAX_CHARS, agentToolResultMaxChars);
        }
        when(ctx.getConfig()).thenReturn(config);
        when(ctx.getSensoryMemory()).thenReturn(sensory);
        when(ctx.<Object>durableExecute(any()))
                .thenAnswer(
                        invocation -> invocation.<DurableCallable<Object>>getArgument(0).call());
        doAnswer(invocation -> sentEvents.add(invocation.getArgument(0)))
                .when(ctx)
                .sendEvent(any());
        return ctx;
    }
}
