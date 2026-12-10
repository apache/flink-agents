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

package org.apache.flink.agents.runtime.context;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.actions.ToolCallAction;
import org.apache.flink.agents.plan.tools.HookedTool;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.actionstate.ActionState;
import org.apache.flink.agents.runtime.actionstate.ActionStateSerde;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.utils.RuntimeIdentity;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ToolHookRecoveryTest {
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
                        "search",
                        tool,
                        List.of(
                                ctx -> {
                                    before.incrementAndGet();
                                    return ctx;
                                }),
                        List.of(
                                ctx -> {
                                    after.incrementAndGet();
                                    return ctx.withResult(
                                            ToolResponse.text(ctx.getResult().getText() + "-post"));
                                }));
        BaseChatModelSetup model = mock(BaseChatModelSetup.class);
        when(model.getToolNames()).thenReturn(List.of("search"));
        ResourceCache resources = mock(ResourceCache.class);
        when(resources.getResource("model", ResourceType.CHAT_MODEL)).thenReturn(model);
        when(resources.getResource("search", ResourceType.TOOL)).thenReturn(hooked);

        ActionState state =
                new ActionState(
                        new ToolRequestEvent(
                                "model", List.of(new ToolCallBlock("call", "search", Map.of()))));
        AtomicReference<byte[]> persisted = new AtomicReference<>();
        AgentPlan plan = new AgentPlan(Map.of());
        plan.getConfig().set(AgentExecutionOptions.TOOL_CALL_ASYNC, false);
        for (int attempt = 0; attempt < 2; attempt++) {
            RunnerContextImpl ctx =
                    new RunnerContextImpl(
                            new FlinkAgentsMetricGroupImpl(
                                    UnregisteredMetricGroups
                                            .createUnregisteredOperatorMetricGroup()),
                            () -> {},
                            plan,
                            resources,
                            "job",
                            TypeInformation.of(Event.class)
                                    .createSerializer(new SerializerConfigImpl()));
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
                                    persisted.set(ActionStateSerde.serialize(current)));
            ToolCallAction.processToolRequest(state.getTaskEvent(), ctx);
            ToolResponseEvent response = ToolResponseEvent.fromEvent(ctx.getPendingEvents().get(0));
            assertThat(response.getResponses().get("call").getText()).isEqualTo("raw-post");
            state = ActionStateSerde.deserialize(persisted.get());
            assertThat(state.getCallResultCount()).isOne();
        }
        assertThat(calls).hasValue(1);
        assertThat(before).hasValue(1);
        assertThat(after).hasValue(1);
    }
}
