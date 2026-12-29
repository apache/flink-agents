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
package org.apache.flink.agenticstreams.resource.test;

import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;

import static org.apache.flink.agenticstreams.resource.test.CrossLanguageTestPreparationUtils.startMCPServer;

/**
 * End-to-end test for a YAML-declared Java MCP server from the Java entry point.
 *
 * <p>Loads {@code yaml_java_mcp_server.yaml} through {@code AgentsExecutionEnvironment.loadYaml},
 * so the whole chain is exercised: YAML declaration ({@code clazz: mcp} with {@code type: java}) →
 * plan provider naming → {@code JavaMCPResourceDiscovery} against a real FastMCP endpoint → the
 * discovered {@code add} tool and {@code ask_sum} prompt used by the Java action. Skipped when the
 * MCP server cannot start or the JVM is below JDK 17.
 */
public class YamlJavaMCPCrossLanguageTest {
    private final Process mcpServerProcess;

    public YamlJavaMCPCrossLanguageTest() {
        this.mcpServerProcess = startMCPServer();
    }

    @AfterEach
    public void stopMCPServer() {
        if (mcpServerProcess != null) {
            mcpServerProcess.destroy();
        }
    }

    @Test
    public void testYamlJavaMCPServer() throws Exception {
        Assumptions.assumeTrue(mcpServerProcess != null, "MCP Server is not running");
        Assumptions.assumeTrue(
                Runtime.version().feature() >= 17, "the bundled Java MCP server requires JDK 17+");

        // Create the execution environment
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);

        DataStream<String> inputStream = env.fromData("An input message to invoke the Test Action");

        // Create the agents execution environment and load the YAML-declared agent
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agentsEnv.loadYaml(
                Paths.get(
                        getClass()
                                .getClassLoader()
                                .getResource("yaml_java_mcp_server.yaml")
                                .toURI()));
        Agent agent = agentsEnv.getAgents().get("yaml_java_mcp_agent");
        Assertions.assertNotNull(agent, "yaml_java_mcp_agent was not registered by loadYaml");

        // Apply the agent to the DataStream
        DataStream<Object> outputStream =
                agentsEnv
                        .fromDataStream(inputStream, (KeySelector<String, String>) value -> value)
                        .apply(agent)
                        .toDataStream();

        // Collect the results
        CloseableIterator<Object> results = outputStream.collectAsync();

        // Execute the pipeline
        agentsEnv.execute();

        Assertions.assertTrue(results.hasNext(), "No output received from yaml_java_mcp_agent");
        Assertions.assertEquals(
                "PASSED",
                results.next(),
                "the YAML-declared Java MCP server did not serve the tool and prompt");
    }
}
