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

import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.agents.api.agents.ReActAgent;
import org.apache.flink.agents.api.annotation.ToolParam;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.ToolCallRequest;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.hooks.ToolHookPoint;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies the tool hook chain installed by operator open in a bounded Flink job. */
public class ToolHookJobTest {
    public static String echo(@ToolParam(name = "value") String value) {
        return "tool(" + value + ")";
    }

    public static ToolHookContext prepare(ToolHookContext ctx) {
        String value = ctx.getRequest().getParameters().getParameter("value", String.class);
        return ctx.withRequest(
                ToolCallRequest.of(
                        ctx.getRequest().getToolName(),
                        new ToolParameters(Map.of("value", "pre(" + value + ")"))));
    }

    public static ToolHookContext finish(ToolHookContext ctx) {
        return ctx.withResult(ToolResponse.text("post(" + ctx.getResult().getText() + ")"));
    }

    @Test
    @Timeout(60)
    void runsBothHooksThroughTheBuiltInToolAction(@TempDir Path dir) throws Exception {
        ReActAgent agent =
                ReActAgent.builder().chatModel(ChatCallIntegrationTest.ChatAgent.model()).build();
        agent.addResource(
                "connection",
                ResourceType.CHAT_MODEL_CONNECTION,
                ChatCallIntegrationTest.ChatAgent.connection());
        agent.addResource(
                "echo",
                ResourceType.TOOL,
                Tool.fromMethod(ToolHookJobTest.class.getMethod("echo", String.class)));
        agent.addResource(
                "prepare",
                ResourceType.HOOK,
                Hook.fromMethod(ToolHookJobTest.class.getMethod("prepare", ToolHookContext.class)));
        agent.addHooks(ResourceType.TOOL, "echo", ToolHookPoint.PRE_CALL, List.of("prepare"));
        agent.addHooks(ResourceType.TOOL, "echo", ToolHookPoint.POST_CALL, List.of("finish"));

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        AgentsExecutionEnvironment agents = AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agents.loadYaml(
                Files.writeString(
                        dir.resolve("hooks.yaml"),
                        "hooks:\n  - name: finish\n    type: java\n    function: "
                                + ToolHookJobTest.class.getName()
                                + ":finish\n    parameter_types: ["
                                + ToolHookContext.class.getName()
                                + "]\n"));
        try (CloseableIterator<Object> output =
                agents.fromDataStream(
                                env.fromElements("x"),
                                new ChatCallIntegrationTest.InputKeySelector())
                        .apply(agent)
                        .toDataStream()
                        .collectAsync()) {
            agents.execute();
            assertThat(output).toIterable().containsExactly("answer:post(tool(pre(x)))");
        }
    }
}
