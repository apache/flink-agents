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

package org.apache.flink.agents.integration.test;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.EventType;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.Action;
import org.apache.flink.agents.api.annotation.ChatModelConnection;
import org.apache.flink.agents.api.annotation.ChatModelSetup;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.model.routing.ModelRouter;
import org.apache.flink.agents.api.chat.model.routing.Strategies;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Agent for {@link DeploymentRoutingE2ETest}: one chat model whose connection routes over two
 * OpenAI-compatible endpoints. Set {@link #primaryUrl} and {@link #backupUrl} before building the
 * agent plan. The two actions are also referenced by the YAML fixture {@code
 * deployment_routing_agent.yaml}, which names its setup {@code chatModel} as well.
 */
public class DeploymentRoutingE2EAgent extends Agent {

    static String primaryUrl;
    static String backupUrl;

    /** The resource the chat requests are sent to: the setup, or the router declared below. */
    static String target = "chatModel";

    public DeploymentRoutingE2EAgent() {
        // A model router whose candidate is the setup that uses the deployment routing connection.
        addResource(
                "router",
                ResourceType.MODEL_ROUTER,
                ModelRouter.of("chatModel")
                        .strategy(Strategies.rules(Map.of("chatModel", "question")))
                        .defaultModel("chatModel")
                        .build());
    }

    @ChatModelConnection
    public static ResourceDescriptor primary() {
        return endpoint(primaryUrl);
    }

    @ChatModelConnection
    public static ResourceDescriptor backup() {
        return endpoint(backupUrl);
    }

    private static ResourceDescriptor endpoint(String url) {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION)
                .addInitialArgument("api_key", "test-key")
                .addInitialArgument("api_base_url", url)
                // Fail over at once instead of repeating the call on the same endpoint.
                .addInitialArgument("max_retries", 0)
                .build();
    }

    @ChatModelConnection
    public static ResourceDescriptor deployments() {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.DEPLOYMENT_ROUTING_CONNECTION)
                .addInitialArgument("members", List.of("primary", "backup"))
                // Longer than any test run, so the calls after the first never try the primary.
                .addInitialArgument("cooldown", Duration.ofHours(1))
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor chatModel() {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP)
                .addInitialArgument("connection", "deployments")
                .addInitialArgument("model", "gpt-4o-mini")
                .build();
    }

    @Action(EventType.InputEvent)
    public static void sendChatRequest(Event event, RunnerContext ctx) throws Exception {
        String question = (String) InputEvent.fromEvent(event).getInput();
        ctx.sendEvent(
                new ChatRequestEvent(
                        target,
                        Collections.singletonList(new ChatMessage(MessageRole.USER, question))));
    }

    /** Emits the answer with the member that gave it and the members that failed before it. */
    @Action(EventType.ChatResponseEvent)
    public static void emitAnswer(Event event, RunnerContext ctx) throws Exception {
        ChatResult response = ChatResponseEvent.fromEvent(event).getResponse();
        Map<?, ?> routing = (Map<?, ?>) response.getMetadata().get("deployment_routing");
        ctx.sendEvent(
                new OutputEvent(
                        response.getText()
                                + " | member="
                                + routing.get("member")
                                + " | failed_members="
                                + routing.get("failed_members")));
    }
}
