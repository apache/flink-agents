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
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.context.DurableCallable;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.actions.ChatModelAction;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatHookRecoveryTest {
    @Test
    void replaysThePostProcessedResultWithoutReenteringHooks() throws Exception {
        AtomicInteger pre = new AtomicInteger();
        AtomicInteger post = new AtomicInteger();
        BaseChatModelSetup delegate = mock(BaseChatModelSetup.class);
        when(delegate.getConnectionName()).thenReturn("server");
        when(delegate.chat(any(List.class), any(Map.class), any(Map.class)))
                .thenReturn(new ChatResult(ChatMessage.assistant("raw")));
        HookedChatModelSetup model =
                new HookedChatModelSetup(
                        delegate,
                        List.of(
                                ctx -> {
                                    pre.incrementAndGet();
                                    return ctx;
                                }),
                        List.of(
                                ctx -> {
                                    post.incrementAndGet();
                                    return ctx.setResult(
                                            new ChatResult(ChatMessage.assistant("processed")));
                                }));
        ChatRequestEvent request =
                new ChatRequestEvent("model", List.of(ChatMessage.user("hello")));
        ActionState state = new ActionState(request);
        AtomicReference<byte[]> persisted = new AtomicReference<>();
        for (int attempt = 0; attempt < 2; attempt++) {
            RunnerContextImpl ctx =
                    new RunnerContextImpl(
                            new FlinkAgentsMetricGroupImpl(
                                    UnregisteredMetricGroups
                                            .createUnregisteredOperatorMetricGroup()),
                            () -> {},
                            new AgentPlan(Map.of()),
                            mock(ResourceCache.class),
                            "job",
                            TypeInformation.of(Event.class)
                                    .createSerializer(new SerializerConfigImpl()),
                            false);
            ctx.setOutputIdentities(new RuntimeIdentity.OutputIdentityAllocator("execution"));
            ctx.actionName = "chat_model_action";
            ctx.durableExecutionContext =
                    new RunnerContextImpl.DurableExecutionContext(
                            "key",
                            1L,
                            ChatModelAction.getChatModelAction(),
                            request,
                            state,
                            (key, sequence, action, event, current) ->
                                    persisted.set(ActionStateSerde.serialize(current)));
            ChatResult result =
                    ctx.durableExecute(
                            new DurableCallable<ChatResult>() {
                                @Override
                                public String getId() {
                                    return "chat";
                                }

                                @Override
                                public Class<ChatResult> getResultClass() {
                                    return ChatResult.class;
                                }

                                @Override
                                public ChatResult call() {
                                    return model.chat(List.of(), Map.of(), Map.of());
                                }
                            });
            assertThat(result.getText()).isEqualTo("processed");
            state = ActionStateSerde.deserialize(persisted.get());
        }
        assertThat(pre).hasValue(1);
        assertThat(post).hasValue(1);
        verify(delegate, times(1)).chat(any(List.class), any(Map.class), any(Map.class));
    }
}
