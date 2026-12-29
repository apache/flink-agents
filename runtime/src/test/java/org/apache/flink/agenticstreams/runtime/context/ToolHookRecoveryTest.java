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

import com.fasterxml.jackson.core.JsonProcessingException;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.event.ToolRequestEvent;
import org.apache.flink.agenticstreams.api.event.ToolResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.actions.ToolCallAction;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionState;
import org.apache.flink.agenticstreams.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.utils.RuntimeIdentity;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ToolHookRecoveryTest {
    private byte[] persisted;

    @Test
    void replaysFinalToolResultWithoutRunningHooksAgain() throws Exception {
        AtomicInteger before = new AtomicInteger();
        AtomicInteger after = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        Tool tool =
                new Tool(new ToolMetadata("search", "Search", "{}")) {
                    @Override
                    public ToolType getToolType() {
                        return ToolType.FUNCTION;
                    }

                    @Override
                    public ToolResponse call(ToolParameters params) {
                        calls.incrementAndGet();
                        return ToolResponse.text("raw");
                    }
                };
        HookedTool hooked =
                new HookedTool(
                        tool,
                        List.of(
                                ctx -> {
                                    before.incrementAndGet();
                                    return ctx;
                                }),
                        List.of(
                                ctx -> {
                                    after.incrementAndGet();
                                    return ctx.setResult(
                                            ToolResponse.text(ctx.getResult().getText() + "-post"));
                                }));
        ActionState state =
                new ActionState(
                        new ToolRequestEvent(
                                "model", List.of(new ToolCallBlock("call", "search", Map.of()))));
        for (int attempt = 0; attempt < 2; attempt++) {
            RunnerContextImpl ctx = createContext(state, hooked);
            ToolCallAction.processToolRequest(state.getTaskEvent(), ctx);
            ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.getPendingEvents().get(0));
            ToolResponse replayed = response.getResponses().get(0);
            assertThat(replayed.getText()).isEqualTo("raw-post");
            assertThat(replayed.getCallId()).isEqualTo("call");
            assertThat(replayed.getToolName()).isEqualTo("search");
            state = ActionStateSerde.deserialize(persisted);
            assertThat(state.getCallResultCount()).isOne();
        }
        assertThat(calls).hasValue(1);
        assertThat(before).hasValue(1);
        assertThat(after).hasValue(1);
    }

    @Test
    void unserializableToolResultStopsLaterCallsUntilRecovery() throws Exception {
        List<String> calls = new ArrayList<>();
        Tool tool = mock(Tool.class);
        when(tool.getToolType()).thenReturn(ToolType.FUNCTION);
        when(tool.call(any(ToolParameters.class)))
                .thenAnswer(
                        invocation -> {
                            ToolParameters params = invocation.getArgument(0);
                            String query = params.getParameter("query", String.class);
                            calls.add(query);
                            ToolResponse response = ToolResponse.text(query);
                            return calls.size() == 2
                                    ? response.withMetadata(Map.of("handle", new Object()))
                                    : response;
                        });
        ToolRequestEvent request =
                new ToolRequestEvent(
                        "model",
                        List.of(
                                new ToolCallBlock(
                                        "1", "search", new HashMap<>(Map.of("query", "a"))),
                                new ToolCallBlock(
                                        "2", "search", new HashMap<>(Map.of("query", "b"))),
                                new ToolCallBlock(
                                        "3", "search", new HashMap<>(Map.of("query", "c")))));
        RunnerContextImpl ctx = createContext(new ActionState(request), tool);

        assertThatThrownBy(() -> ToolCallAction.processToolRequest(request, ctx))
                .isInstanceOf(UncapturableException.class)
                .hasCauseInstanceOf(JsonProcessingException.class);
        assertThat(calls).containsExactly("a", "b");
        assertThat(ctx.getPendingEvents()).isEmpty();

        ActionState restored = ActionStateSerde.deserialize(persisted);
        assertThat(restored.getCallResultCount()).isOne();
        ToolCallAction.processToolRequest(restored.getTaskEvent(), createContext(restored, tool));
        assertThat(calls).containsExactly("a", "b", "b", "c");
    }

    private RunnerContextImpl createContext(ActionState state, Tool tool) throws Exception {
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        when(model.getToolNames()).thenReturn(List.of("search"));
        ResourceCache resources = mock(ResourceCache.class);
        when(resources.getResource("model", ResourceType.CHAT_MODEL)).thenReturn(model);
        when(resources.getResource("search", ResourceType.TOOL)).thenReturn(tool);
        AgentPlan plan = new AgentPlan(Map.of());
        plan.getConfig().set(AgentExecutionOptions.TOOL_CALL_ASYNC, false);
        RunnerContextImpl ctx =
                new RunnerContextImpl(
                        new FlinkAgentsMetricGroupImpl(
                                UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup()),
                        () -> {},
                        plan,
                        resources,
                        "job",
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        ctx.setOutputIdentities(new RuntimeIdentity.OutputIdentityAllocator("execution"));
        ctx.actionName = "tool_call_action";
        ctx.durableExecutionContext =
                new RunnerContextImpl.DurableExecutionContext(
                        "key",
                        1L,
                        ToolCallAction.getToolCallAction(),
                        state.getTaskEvent(),
                        state,
                        (key, sequence, action, event, current) ->
                                persisted = ActionStateSerde.serialize(current));
        return ctx;
    }
}
