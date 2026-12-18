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

package org.apache.flink.agents.resource.test;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelConnection;
import org.apache.flink.agents.api.embedding.model.EmbeddingResult;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.function.PythonFunction;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.subagent.InternalSubagentResourceDescriptorBuilder;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.runtime.CompileUtils;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs a Python action of an internal sub-agent on a real operator and checks that it resolves Java
 * resources through the child's own Java {@link ResourceContext}.
 *
 * <p>The child shadows one root Java resource, declares one of its own, and inherits one from the
 * root. If the child's Python resource cache were bound to the root's Java resource context, the
 * shadowed resource would resolve to the root's declaration and the child-only resource would not
 * resolve at all.
 */
@Timeout(120)
public class SubagentJavaResourceBridgeTest {
    private static final String FIXTURES =
            "flink_agents.runtime.tests.subagent_java_resource_bridge";
    private static final String CALL_ID = "child-call";
    private static final String CHILD_TOOL = "_subagent_child";

    /** Supplies model scope for directly emitted tool requests without a provider connection. */
    public static class ToolRequestModel extends BaseChatModelSetup {
        public ToolRequestModel(ResourceDescriptor descriptor, ResourceContext context) {
            super(descriptor, context);
        }

        @Override
        public void open() {}

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }
    }

    /** Embeds every input to the value it was declared with, identifying the declaration. */
    public static class FixedEmbeddingConnection extends BaseEmbeddingModelConnection {
        private final float value;

        public FixedEmbeddingConnection(ResourceDescriptor descriptor, ResourceContext context) {
            super(descriptor, context);
            this.value = ((Number) descriptor.getArgument("value")).floatValue();
        }

        @Override
        public EmbeddingResult<List<float[]>> embed(
                List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
            return new EmbeddingResult<>(
                    blocks.stream().map(block -> new float[] {value}).collect(Collectors.toList()),
                    null);
        }
    }

    @Test
    @EnabledForJreRange(min = JRE.JAVA_21)
    void pythonChildActionResolvesJavaResourcesThroughTheChildContext() throws Exception {
        Path projectRoot = projectRoot();
        Configuration config = new Configuration();
        config.setString("restart-strategy.type", "disable");
        config.setString(
                "python.executable", System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"));
        config.setString(
                "python.pythonpath",
                projectRoot.resolve("python")
                        + File.pathSeparator
                        + System.getenv().getOrDefault("PYTHONPATH", ""));
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment(config);
        env.setParallelism(1);

        Agent child =
                new Agent()
                        .addResource("conn", ResourceType.EMBEDDING_MODEL_CONNECTION, connection(2))
                        .addResource(
                                "child_only",
                                ResourceType.EMBEDDING_MODEL_CONNECTION,
                                connection(4))
                        .addAction(
                                "child",
                                new String[] {InputEvent.EVENT_TYPE},
                                PythonFunction.of(FIXTURES, "child_action"),
                                null);
        Agent parent = new Agent();
        parent.addResource("conn", ResourceType.EMBEDDING_MODEL_CONNECTION, connection(1));
        parent.addResource("shared", ResourceType.EMBEDDING_MODEL_CONNECTION, connection(3));
        parent.addResource(
                "model",
                ResourceType.CHAT_MODEL,
                ResourceDescriptor.Builder.newBuilder(ToolRequestModel.class.getName())
                        .addInitialArgument("connection", "test")
                        .addInitialArgument("tools", List.of(CHILD_TOOL))
                        .build());
        parent.addResource(
                "child",
                ResourceType.AGENT,
                new InternalSubagentResourceDescriptorBuilder()
                        .agent(child)
                        .inputSchema(
                                "{\"type\":\"object\",\"properties\":{\"prompt\":{\"type\":\"string\"}}}")
                        .build());
        parent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                SubagentJavaResourceBridgeTest.class.getMethod(
                        "requestChild", Event.class, RunnerContext.class));
        parent.addAction(
                new String[] {ToolResponseEvent.EVENT_TYPE},
                SubagentJavaResourceBridgeTest.class.getMethod(
                        "receiveChild", Event.class, RunnerContext.class));

        AgentConfiguration agentConfig = new AgentConfiguration();
        AgentPlan compiled = new AgentPlan(parent, agentConfig);
        Map<String, Action> actions = new LinkedHashMap<>(compiled.getActions());
        // This test drives tool requests directly, without an LLM's chat continuation.
        actions.remove("chat_model_action");
        AgentPlan plan = new AgentPlan(actions, compiled.getResourceProviders(), agentConfig);

        List<Object> outputs = new ArrayList<>();
        try (CloseableIterator<Object> results =
                CompileUtils.connectToAgent(env.fromData("probe"), value -> 0L, plan)
                        .collectAsync()) {
            env.execute();
            results.forEachRemaining(outputs::add);
        }

        // The shadowed and child-only resources come from the child's declarations, while the
        // root-only resource is still inherited from the root.
        assertThat(outputs).singleElement().asString().contains("conn=2,child_only=4,shared=3");
    }

    public static void requestChild(Event event, RunnerContext ctx) {
        ctx.sendEvent(
                new ToolRequestEvent(
                        "model",
                        List.of(
                                new ToolCallBlock(
                                        CALL_ID,
                                        CHILD_TOOL,
                                        Map.of(
                                                "prompt",
                                                InputEvent.fromEvent(event).getInput())))));
    }

    public static void receiveChild(Event event, RunnerContext ctx) {
        ToolResponseEvent response = ToolResponseEvent.fromEvent(event);
        if (!Boolean.TRUE.equals(response.getSuccess().get(CALL_ID))) {
            throw new IllegalStateException(
                    "Sub-agent call failed: " + response.getError().get(CALL_ID));
        }
        ctx.sendEvent(new OutputEvent(response.getResponses().get(CALL_ID).getText()));
    }

    private static ResourceDescriptor connection(int value) {
        return ResourceDescriptor.Builder.newBuilder(FixedEmbeddingConnection.class.getName())
                .addInitialArgument("value", value)
                .build();
    }

    private static Path projectRoot() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agents"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        return root;
    }
}
