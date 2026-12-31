/*
 *
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.flink.agenticstreams.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.annotation.ChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentPlanDeclareChatModelTest {

    private AgentPlan agentPlan;

    private static final class MockConfiguration extends BaseChatModelSetupConfiguration {
        public static final ResourceOption<String> ENDPOINT =
                ResourceOption.builder("endpoint", String.class).build();
        public static final ResourceOption<Integer> TOP_K =
                ResourceOption.builder("topK", Integer.class).build();
        public static final ResourceOption<Double> TOP_P =
                ResourceOption.builder("topP", Double.class).build();

        MockConfiguration(Map<String, Object> arguments) {
            super(arguments, List.of(TOP_K, TOP_P));
        }
    }

    public static class MockChatModel extends BaseChatModelSetup {
        public MockChatModel(ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(
                    descriptor,
                    resourceContext,
                    new MockConfiguration(configurationArguments(descriptor)));
        }

        @Override
        public void open() {
            // do nothing
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }

        @Override
        public ChatResult chat(ChatRequest request) {
            List<ChatMessage> messages = request.getMessages();

            // Return a deterministic response based on prompt name to assert on.
            return ChatFixtures.response("ok:" + messages.get(0).getText());
        }
    }

    static class ChatAgent extends Agent {
        @ChatModelSetup
        public static ResourceDescriptor testChatModel() {
            return ResourceDescriptor.Builder.newBuilder(MockChatModel.class.getName())
                    .addInitialArgument("connection", "test")
                    .addInitialArgument("endpoint", "127.0.0.1")
                    .addInitialArgument("topK", 5)
                    .addInitialArgument("topP", 0.2)
                    .addInitialArgument("prompt", "myPrompt")
                    .addInitialArgument("tools", List.of("calculate"))
                    .build();
        }

        @Action(EventType.InputEvent)
        public void onInput(Event e, RunnerContext ctx) {
            // no-op for this test; validates action registration signature
        }
    }

    @BeforeEach
    void setup() throws Exception {
        agentPlan = new AgentPlan(new ChatAgent());
    }

    /** Resolves a resource directly from its provider. */
    private Resource resolveResource(String name, ResourceType type) throws Exception {
        return agentPlan
                .getResourceProviders()
                .get(type)
                .get(name)
                .provide(
                        TestResourceContexts.fromGetResource(
                                (n, t) -> {
                                    throw new UnsupportedOperationException(
                                            "No dependencies expected");
                                }));
    }

    @Test
    @DisplayName("Discover @ChatModel in AgentPlan resource providers")
    void discoverChatModel() {
        Map<ResourceType, Map<String, ResourceProvider>> providers =
                agentPlan.getResourceProviders();
        assertTrue(providers.containsKey(ResourceType.CHAT_MODEL));
        Map<String, ResourceProvider> cm = providers.get(ResourceType.CHAT_MODEL);
        assertTrue(cm.containsKey("testChatModel"));
    }

    @Test
    @DisplayName("Retrieve chat model and invoke chat(Prompt)")
    void retrieveAndChat() throws Exception {
        BaseChatModelSetup model =
                (BaseChatModelSetup) resolveResource("testChatModel", ResourceType.CHAT_MODEL);
        assertNotNull(model);

        Prompt prompt = Prompt.fromText("Hello world");
        ChatResult reply =
                model.chat(
                        ChatRequest.builder()
                                .messages(prompt.formatMessages(MessageRole.USER, new HashMap<>()))
                                .build());

        assertFalse(reply.getMessage().getBlocks().isEmpty());
        assertEquals("ok:Hello world", reply.getText());
    }

    @Test
    @DisplayName("AgentPlan JSON round trip keeps chat model usable")
    void jsonRoundTrip() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(agentPlan);
        AgentPlan restored = mapper.readValue(json, AgentPlan.class);

        BaseChatModelSetup model =
                (BaseChatModelSetup)
                        restored.getResourceProviders()
                                .get(ResourceType.CHAT_MODEL)
                                .get("testChatModel")
                                .provide(
                                        TestResourceContexts.fromGetResource(
                                                (n, t) -> {
                                                    throw new UnsupportedOperationException(
                                                            "No dependencies expected");
                                                }));
        ChatResult reply =
                model.chat(
                        ChatRequest.builder()
                                .messages(
                                        Prompt.fromText("Hi")
                                                .formatMessages(MessageRole.USER, new HashMap<>()))
                                .build());
        assertEquals("ok:Hi", reply.getText());
    }

    @Test
    void testAddChatModel() throws Exception {
        Agent agent = new Agent();
        agent.addResource(
                "testChatModel",
                ResourceType.CHAT_MODEL,
                ResourceDescriptor.Builder.newBuilder(MockChatModel.class.getName())
                        .addInitialArgument("connection", "test")
                        .addInitialArgument("endpoint", "127.0.0.1")
                        .addInitialArgument("topK", 5)
                        .addInitialArgument("topP", 0.2)
                        .addInitialArgument("prompt", "myPrompt")
                        .addInitialArgument("tools", List.of("calculate"))
                        .build());
        AgentPlan actualPlan = new AgentPlan(agent);
        BaseChatModelSetup actualChatModel =
                (BaseChatModelSetup)
                        actualPlan
                                .getResourceProviders()
                                .get(ResourceType.CHAT_MODEL)
                                .get("testChatModel")
                                .provide(
                                        TestResourceContexts.fromGetResource(
                                                (n, t) -> {
                                                    throw new UnsupportedOperationException(
                                                            "No dependencies expected");
                                                }));
        BaseChatModelSetup expectedChatModel =
                (BaseChatModelSetup) resolveResource("testChatModel", ResourceType.CHAT_MODEL);
        Assertions.assertEquals(expectedChatModel.getClass(), actualChatModel.getClass());
        Assertions.assertEquals(
                expectedChatModel.getConnectionName(), actualChatModel.getConnectionName());
        Assertions.assertEquals(expectedChatModel.getModel(), actualChatModel.getModel());
        Assertions.assertEquals(expectedChatModel.getPrompt(), actualChatModel.getPrompt());
        Assertions.assertEquals(expectedChatModel.getToolNames(), actualChatModel.getToolNames());
    }
}
