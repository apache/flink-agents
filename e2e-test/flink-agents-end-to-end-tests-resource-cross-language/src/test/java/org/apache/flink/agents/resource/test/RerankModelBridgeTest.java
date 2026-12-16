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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.rerank.BaseRerankModelConnection;
import org.apache.flink.agents.api.rerank.BaseRerankModelSetup;
import org.apache.flink.agents.api.resource.PythonResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.PythonMCPResourceDiscovery;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.python.utils.PythonResourceAdapterImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises named rerank connections through Pemja and the DashScope SDK on loopback. */
class RerankModelBridgeTest {
    @Test
    @Timeout(60)
    void setupsResolveOnePythonConnectionAndSendTheirOwnModels() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    String model = mapper.readTree(exchange.getRequestBody()).get("model").asText();
                    byte[] response =
                            mapper.writeValueAsBytes(
                                    Map.of(
                                            "request_id",
                                            model,
                                            "output",
                                            Map.of(
                                                    "results",
                                                    List.of(
                                                            Map.of(
                                                                    "index",
                                                                    0,
                                                                    "relevance_score",
                                                                    0.9)))));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    try (OutputStream body = exchange.getResponseBody()) {
                        body.write(response);
                    }
                });
        server.start();
        try {
            exerciseSetups("http://127.0.0.1:" + server.getAddress().getPort());
        } finally {
            server.stop(0);
        }
    }

    private void exerciseSetups(String url) throws Exception {
        Agent agent = new Agent();
        agent.addResource(
                "server",
                ResourceType.RERANK_MODEL_CONNECTION,
                PythonResourceDescriptor.Builder.newBuilder(
                                ResourceName.RerankModel.Python.DASHSCOPE_CONNECTION)
                        .addInitialArgument("api_key", "test-key")
                        .addInitialArgument("base_url", url)
                        .build());
        List<String> models = List.of("qwen3-rerank", "qwen3-vl-rerank");
        for (String model : models) {
            agent.addResource(
                    model,
                    ResourceType.RERANK_MODEL,
                    PythonResourceDescriptor.Builder.newBuilder(
                                    ResourceName.RerankModel.Python.DASHSCOPE_SETUP)
                            .addInitialArgument("connection", "server")
                            .addInitialArgument("model", "original")
                            .addInitialArgument("additional_kwargs", Map.of("model", model))
                            .build());
        }
        agent.addResource(
                "default-ranker",
                ResourceType.RERANK_MODEL,
                PythonResourceDescriptor.Builder.newBuilder(
                                "flink_agents.e2e_tests.e2e_tests_resource_cross_language."
                                        + "rerank_model_fixture.DefaultRerankSetup")
                        .build());
        AgentPlan plan = new AgentPlan(agent);
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agents"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        PythonInterpreterConfig config =
                PythonInterpreterConfig.newBuilder()
                        .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                        .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                        .addPythonPaths(root.resolve("python").toString())
                        .build();
        ResourceCache cache = new ResourceCache(plan.getResourceProviders());
        try (PythonInterpreterManager manager =
                        new PythonInterpreterManager(
                                new PythonInterpreter(config),
                                () -> new PythonInterpreter(config));
                PythonResourceAdapterImpl adapter =
                        new PythonResourceAdapterImpl(cache.getResourceContext(), manager, null);
                cache) {
            adapter.open();
            PythonMCPResourceDiscovery.discoverPythonMCPResources(
                    plan.getResourceProviders(), adapter, cache);
            for (String model : models) {
                BaseRerankModelSetup setup =
                        (BaseRerankModelSetup) cache.getResource(model, ResourceType.RERANK_MODEL);
                assertThat(setup.getModel()).isEqualTo(model);
                assertThat(
                                setup.rerank(
                                                TextBlock.of("query"),
                                                List.of(TextBlock.of("candidate")))
                                        .getRequestId())
                        .isEqualTo(model);
                setup.close();
            }
            BaseRerankModelSetup defaultSetup =
                    (BaseRerankModelSetup)
                            cache.getResource("default-ranker", ResourceType.RERANK_MODEL);
            assertThat(defaultSetup.getConnectionName()).isEqualTo("server");
            assertThat(defaultSetup.getModel()).isEqualTo("provider-default");
            assertThat(
                            defaultSetup
                                    .rerank(
                                            TextBlock.of("query"),
                                            List.of(TextBlock.of("candidate")))
                                    .getRequestId())
                    .isEqualTo(defaultSetup.getModel());
            BaseRerankModelConnection connection =
                    (BaseRerankModelConnection)
                            cache.getResource("server", ResourceType.RERANK_MODEL_CONNECTION);
            assertThat(
                            connection
                                    .rerank(
                                            "direct-ranker",
                                            TextBlock.of("query"),
                                            List.of(TextBlock.of("candidate")),
                                            Map.of(),
                                            null)
                                    .getRequestId())
                    .isEqualTo("direct-ranker");
        }
    }
}
