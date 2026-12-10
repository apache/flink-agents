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

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test for the deployment routing chat model connection on a Flink mini cluster. Two
 * {@link MockWebServer}s stand in for two deployments of one model: the primary answers every
 * request with HTTP 503 and the backup answers normally.
 */
class DeploymentRoutingE2ETest {

    private static final String BACKUP_RESPONSE =
            "{\"id\":\"chatcmpl-test\",\"object\":\"chat.completion\",\"created\":0,"
                    + "\"model\":\"gpt-4o-mini\","
                    + "\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"Hello from backup\"},"
                    + "\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}";

    private MockWebServer primary;
    private MockWebServer backup;

    @BeforeEach
    void setUp() throws Exception {
        primary = server(new MockResponse().setResponseCode(503).setBody("{\"error\":{}}"));
        backup =
                server(
                        new MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(BACKUP_RESPONSE));
    }

    @AfterEach
    void tearDown() throws Exception {
        primary.shutdown();
        backup.shutdown();
    }

    @Test
    void failsOverToTheBackupAndKeepsThePrimaryBehindItDuringTheCooldown() throws Exception {
        runJavaDeclaredAgent("chatModel");
    }

    /** The setup that uses the deployment routing connection is the candidate of a model router. */
    @Test
    void modelRouterCandidateFailsOverToTheBackup() throws Exception {
        runJavaDeclaredAgent("router");
    }

    private void runJavaDeclaredAgent(String target) throws Exception {
        DeploymentRoutingE2EAgent.primaryUrl = primary.url("/v1").toString();
        DeploymentRoutingE2EAgent.backupUrl = backup.url("/v1").toString();
        DeploymentRoutingE2EAgent.target = target;
        try {
            StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
            AgentsExecutionEnvironment agentsEnv =
                    AgentsExecutionEnvironment.getExecutionEnvironment(env);
            DataStream<Object> output =
                    agentsEnv
                            .fromDataStream(input(env), sameKey())
                            .apply(new DeploymentRoutingE2EAgent())
                            .toDataStream();

            assertFailoverThenCooldown(agentsEnv, output);
        } finally {
            DeploymentRoutingE2EAgent.target = "chatModel";
        }
    }

    @Test
    void yamlDeclaredConnectionFailsOverToTheBackup(@TempDir Path tempDir) throws Exception {
        String yaml;
        try (InputStream fixture =
                Objects.requireNonNull(
                        getClass()
                                .getClassLoader()
                                .getResourceAsStream("yaml/deployment_routing_agent.yaml"))) {
            yaml = new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
        }
        Path agentFile = tempDir.resolve("deployment_routing_agent.yaml");
        Files.writeString(
                agentFile,
                yaml.replace("PRIMARY_URL", primary.url("/v1").toString())
                        .replace("BACKUP_URL", backup.url("/v1").toString()));

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agentsEnv.loadYaml(agentFile);
        DataStream<Object> output =
                agentsEnv
                        .fromDataStream(input(env), sameKey())
                        .apply("deployment_routing_agent")
                        .toDataStream();

        assertFailoverThenCooldown(agentsEnv, output);
    }

    /**
     * The three questions share one key, so they are processed one after another. The first call
     * tries the primary, gets HTTP 503 and is answered by the backup. That starts the primary's
     * cooldown (one hour here), so the next two calls go to the backup first and the primary sees
     * no further request.
     */
    private void assertFailoverThenCooldown(
            AgentsExecutionEnvironment agentsEnv, DataStream<Object> output) throws Exception {
        List<Object> answers = new ArrayList<>();
        try (CloseableIterator<Object> results = output.collectAsync()) {
            agentsEnv.execute();
            while (results.hasNext()) {
                answers.add(results.next());
            }
        }

        assertThat(answers)
                .containsExactly(
                        "Hello from backup | member=backup | failed_members=[primary]",
                        "Hello from backup | member=backup | failed_members=[]",
                        "Hello from backup | member=backup | failed_members=[]");
        assertThat(primary.getRequestCount()).isEqualTo(1);
        assertThat(backup.getRequestCount()).isEqualTo(3);
    }

    private static DataStream<String> input(StreamExecutionEnvironment env) {
        env.setParallelism(1);
        return env.fromData("first question", "second question", "third question");
    }

    private static KeySelector<String, String> sameKey() {
        return value -> "key";
    }

    private static MockWebServer server(MockResponse response) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(
                new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request) {
                        return response.clone();
                    }
                });
        server.start();
        return server;
    }
}
