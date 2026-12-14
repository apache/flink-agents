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

package org.apache.flink.agents.examples;

import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.agents.api.EventType;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.Action;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.examples.agents.CustomTypesAndResources;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Deployment routing: one chat model served by two Ollama servers, with failover between them.
 *
 * <p>The chat model setup {@code chatModel} uses the connection {@code deployments}, a deployment
 * routing connection over the connections {@code primary} and {@code backup}. No server listens at
 * the primary's address, so the first request fails there and is answered by the backup. That
 * starts the primary's cooldown of 30 seconds, during which the requests go to the backup first.
 * Each output line names the member that answered and the members that failed before it.
 *
 * <p>Model names are illustrative — adjust them to models available on your Ollama server.
 */
public class DeploymentRoutingExample {

    /** Sends each input to the chat model and reports which deployment answered. */
    public static class DeploymentRoutingAgent extends Agent {

        @Action(EventType.InputEvent)
        public static void processInput(InputEvent event, RunnerContext ctx) {
            ctx.sendEvent(
                    new ChatRequestEvent(
                            "chatModel",
                            Collections.singletonList(
                                    new ChatMessage(MessageRole.USER, (String) event.getInput()))));
        }

        @Action(EventType.ChatResponseEvent)
        public static void processChatResponse(ChatResponseEvent event, RunnerContext ctx) {
            if (event.isFailed()) {
                // Every member failed.
                ctx.sendEvent(new OutputEvent("FAILED: " + event.getError()));
                return;
            }
            ChatResult response = event.getResponse();
            Map<?, ?> routing = (Map<?, ?>) response.getMetadata().get("deployment_routing");
            ctx.sendEvent(
                    new OutputEvent(
                            String.format(
                                    "[member=%s, failed_members=%s] %s",
                                    routing.get("member"),
                                    routing.get("failed_members"),
                                    response.getText())));
        }
    }

    /** Runs the example pipeline. */
    public static void main(String[] args) throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);

        // Two deployments of the same model. No server listens at the primary's address.
        agentsEnv
                .addResource(
                        "primary",
                        ResourceType.CHAT_MODEL_CONNECTION,
                        ResourceDescriptor.Builder.newBuilder(
                                        ResourceName.ChatModel.OLLAMA_CONNECTION)
                                .addInitialArgument("host", "http://localhost:11435")
                                .build())
                .addResource(
                        "backup",
                        ResourceType.CHAT_MODEL_CONNECTION,
                        CustomTypesAndResources.OLLAMA_SERVER_DESCRIPTOR);

        // The deployment routing connection tries its members in the declared order.
        agentsEnv.addResource(
                "deployments",
                ResourceType.CHAT_MODEL_CONNECTION,
                ResourceDescriptor.Builder.newBuilder(
                                ResourceName.ChatModel.DEPLOYMENT_ROUTING_CONNECTION)
                        .addInitialArgument("members", List.of("primary", "backup"))
                        .build());

        // The setup uses it like any other connection.
        agentsEnv.addResource(
                "chatModel",
                ResourceType.CHAT_MODEL,
                ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                        .addInitialArgument("connection", "deployments")
                        .addInitialArgument("model", "qwen3:1.7b")
                        .build());

        DataStream<String> requestStream =
                env.fromData(
                        "Name the capital of France in one word.",
                        "Name the capital of Italy in one word.",
                        "Name the capital of Spain in one word.");

        // One key, so the requests run one after another and the cooldown shows in the output.
        DataStream<Object> resultStream =
                agentsEnv
                        .fromDataStream(requestStream, value -> "requests")
                        .apply(new DeploymentRoutingAgent())
                        .toDataStream();

        resultStream.print();

        agentsEnv.execute("Deployment Routing Example Job");
    }
}
