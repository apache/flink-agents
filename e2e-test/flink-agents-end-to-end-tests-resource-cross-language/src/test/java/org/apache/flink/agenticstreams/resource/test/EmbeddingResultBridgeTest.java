/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.flink.agenticstreams.resource.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelConnection;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingResult;
import org.apache.flink.agenticstreams.api.embedding.model.EmbeddingTokenUsage;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.integrations.embeddingmodels.bedrock.BedrockEmbeddingModelSetup;
import org.apache.flink.agenticstreams.integrations.embeddingmodels.ollama.OllamaEmbeddingModelSetup;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.resource.python.PythonEmbeddingModelConnection;
import org.apache.flink.agenticstreams.plan.resource.python.PythonEmbeddingModelSetup;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonResourceAdapterImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;
import pemja.core.object.PyObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercises both embedding bridges without a model server. */
public class EmbeddingResultBridgeTest {
    private static final ResourceDescriptor DESCRIPTOR =
            new ResourceDescriptor(
                    "fixture", Map.of("connection", "connection", "model", "fixture"));

    private static PythonInterpreterConfig interpreterConfig() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agentic_streams"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        return PythonInterpreterConfig.newBuilder()
                .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                .addPythonPaths(root.resolve("python").toString())
                .build();
    }

    @ParameterizedTest(name = "inherited store, Python parent model = {0}")
    @ValueSource(booleans = {false, true})
    void inheritedStoreKeepsItsEmbeddingModel(boolean pythonParent) throws Exception {
        var type = ResourceType.VECTOR_STORE;
        var descriptor =
                new ResourceDescriptor(
                        ResourceName.VectorStore.MILVUS_VECTOR_STORE,
                        Map.of("embedding_model", "emb"));
        var plan = new AgentPlan(new Agent().addResource("docs", type, descriptor));
        var loader = getClass().getClassLoader();
        var config = interpreterConfig();
        try (var manager =
                        new PythonInterpreterManager(
                                new PythonInterpreter(config),
                                () -> new PythonInterpreter(config));
                var parent = new ResourceCache(plan.getResourceProviders());
                var scope = new PythonResourceScope(manager, plan, parent);
                var child = new ResourceCache(Map.of(), loader, parent);
                var adapter =
                        scope.executor.initializeResourceScope(
                                "child",
                                new ObjectMapper().writeValueAsString(new AgentPlan(new Agent())),
                                child.getResourceContext())) {
            manager.exec(
                    "from flink_agentic_streams.runtime.tests import embedding_result_bridge as bridge");
            manager.exec("python_model = bridge.create_model(True)");
            var pythonModel =
                    new PythonEmbeddingModelSetup(
                            scope.adapter,
                            (PyObject) manager.get("python_model"),
                            DESCRIPTOR,
                            null);
            var javaModel =
                    new OllamaEmbeddingModelSetup(
                            DESCRIPTOR,
                            TestResourceContexts.fromGetResource(
                                    (name, kind) -> new ModelNameConnection()));
            javaModel.open();
            parent.put("emb", ResourceType.EMBEDDING_MODEL, pythonParent ? pythonModel : javaModel);
            child.put("emb", ResourceType.EMBEDDING_MODEL, pythonParent ? javaModel : pythonModel);

            try (PyObject wrapped = adapter.getResource("docs", type.getValue())) {
                manager.set("store", wrapped);
                manager.exec("uses_python = store.embedding_model is python_model");
                assertThat(manager.get("uses_python")).isEqualTo(pythonParent);
                manager.exec("vector = store.embedding_model.embed('abc').embeddings");
                // Python embeds the text length. Java embeds the model name length.
                int expected = pythonParent ? "abc".length() : javaModel.getModel().length();
                assertThat(manager.get("vector")).isEqualTo(List.of((double) expected));
            }
        }
    }

    @Test
    void bedrockConvertsPythonDimensionsBeforeDispatch() throws Exception {
        List<Object> dimensions = new ArrayList<>();
        var connection =
                new BaseEmbeddingModelConnection(DESCRIPTOR, null) {
                    @Override
                    public EmbeddingResult<List<float[]>> embed(
                            List<? extends DataContentBlock> blocks,
                            Map<String, Object> parameters) {
                        dimensions.add(parameters.get("dimensions"));
                        return new EmbeddingResult<>(List.of(new float[] {1}), null);
                    }
                };
        var setup =
                new BedrockEmbeddingModelSetup(
                        new ResourceDescriptor(
                                ResourceName.EmbeddingModel.BEDROCK_SETUP,
                                Map.of("connection", "conn", "dimensions", 1024)),
                        TestResourceContexts.fromGetResource((name, type) -> connection));
        setup.open();
        try (var interpreter = new PythonInterpreter(interpreterConfig())) {
            interpreter.exec(
                    "from flink_agentic_streams.runtime.tests import embedding_result_bridge as bridge");
            interpreter.set("resource", setup);
            interpreter.set("adapter", new JavaResourceAdapter(null, getClass().getClassLoader()));
            interpreter.exec("bedrock = bridge.wrap_java_setup(resource, adapter)");
            interpreter.exec("assert bedrock.model == 'amazon.titan-embed-text-v2:0'");
            interpreter.exec("bedrock.embed('query', dimensions=512)");
            assertThat(dimensions).containsExactly(512);
            interpreter.exec("bedrock.embed(['clear'], dimensions=None)");
            assertThatThrownBy(() -> interpreter.exec("bedrock.embed('bad', dimensions=768)"))
                    .hasMessageContaining("dimensions");
            assertThatThrownBy(
                            () ->
                                    interpreter.exec(
                                            "bedrock.embed('overflow', dimensions=4294967808)"))
                    .hasMessageContaining("dimensions");
            interpreter.exec("bedrock.embed('default')");
        }
        assertThat(dimensions).containsExactly(512, null, 1024);
    }

    @Test
    void preservesShapeAndOptionalUsageForConnectionsAndSetups() throws Exception {
        PythonInterpreterConfig config = interpreterConfig();
        PythonInterpreter interpreter = new PythonInterpreter(config);
        try (PythonInterpreterManager manager =
                new PythonInterpreterManager(interpreter, () -> new PythonInterpreter(config))) {
            interpreter.exec("from flink_agentic_streams.runtime import python_java_utils");
            interpreter.exec(
                    "from flink_agentic_streams.runtime.tests import embedding_result_bridge as bridge");
            PythonResourceAdapterImpl adapter = new PythonResourceAdapterImpl(null, manager, null);
            PythonEmbeddingModelConnection connection =
                    new PythonEmbeddingModelConnection(
                            adapter,
                            (PyObject) interpreter.invoke("bridge.create_model", false),
                            DESCRIPTOR,
                            null);
            PythonEmbeddingModelSetup setup =
                    new PythonEmbeddingModelSetup(
                            adapter,
                            (PyObject) interpreter.invoke("bridge.create_model", true),
                            DESCRIPTOR,
                            null);
            try {
                for (boolean usage : new boolean[] {false, true}) {
                    Map<String, Object> params = Map.of("dimension", 1, "report_usage", usage);
                    assertSingle(connection.embed("abc", params), 3.0f, usage);
                    assertSingle(setup.embed("abc", params), 3.0f, usage);
                    ImageBlock image = ImageBlock.fromBase64("image/png", "aGk=");
                    assertSingle(connection.embed(image, params), 9.0f, usage);
                    assertSingle(setup.embed(image, params), 9.0f, usage);
                    assertBatch(
                            connection.embed(List.of(new TextBlock("abc")), params),
                            List.of(3.0f),
                            usage);
                    assertBatch(
                            setup.embed(List.of(new TextBlock("abc")), params),
                            List.of(3.0f),
                            usage);
                    List<DataContentBlock> blocks = List.of(new TextBlock("abc"), image);
                    assertBatch(connection.embed(blocks, params), List.of(3.0f, 9.0f), usage);
                    assertBatch(setup.embed(blocks, params), List.of(3.0f, 9.0f), usage);
                    assertBatch(connection.embed(List.of(), params), List.of(), usage);
                    assertBatch(setup.embed(List.of(), params), List.of(), usage);
                }
                assertSingle(setup.embed("abc"), 3.0f, true);
            } finally {
                setup.close();
                connection.close();
            }

            JavaResourceAdapter javaAdapter =
                    new JavaResourceAdapter(null, getClass().getClassLoader());
            for (String provider : List.of("ollama", "text", "multimodal")) {
                String expectedModel =
                        provider.equals("ollama")
                                ? "nomic-embed-text"
                                : provider.equals("text")
                                        ? "text-embedding-v4"
                                        : "qwen3-vl-embedding";
                for (boolean explicitNull : new boolean[] {false, true}) {
                    Map<String, Object> arguments = new HashMap<>();
                    arguments.put("connection", "conn");
                    if (explicitNull) {
                        arguments.put("model", null);
                    }
                    PythonEmbeddingModelSetup defaultSetup =
                            new PythonEmbeddingModelSetup(
                                    adapter,
                                    (PyObject)
                                            interpreter.invoke(
                                                    "bridge.create_default_setup",
                                                    provider,
                                                    explicitNull),
                                    new ResourceDescriptor("fixture", arguments),
                                    null);
                    try {
                        defaultSetup.open();
                        assertThat(defaultSetup.getModel()).isEqualTo(expectedModel);
                        assertThat(defaultSetup.embed("text").getEmbeddings())
                                .containsExactly((float) expectedModel.length());
                        assertThat(
                                        defaultSetup
                                                .embed("text", Map.of("model", "override"))
                                                .getEmbeddings())
                                .containsExactly(8.0f);
                    } finally {
                        defaultSetup.close();
                    }
                }
            }
            OllamaEmbeddingModelSetup ollamaSetup =
                    new OllamaEmbeddingModelSetup(
                            new ResourceDescriptor(
                                    OllamaEmbeddingModelSetup.class.getName(),
                                    Map.of("connection", "conn")),
                            TestResourceContexts.fromGetResource(
                                    (name, type) -> new ModelNameConnection()));
            ollamaSetup.open();
            assertThat(
                            interpreter.invoke(
                                    "bridge.check_java_setup_default", ollamaSetup, javaAdapter))
                    .isEqualTo(true);
            assertThat(
                            interpreter.invoke(
                                    "bridge.check_java_model",
                                    new FixtureConnection(),
                                    javaAdapter,
                                    false))
                    .isEqualTo(true);
            FixtureSetup fixtureSetup = new FixtureSetup();
            fixtureSetup.open();
            assertThat(
                            interpreter.invoke(
                                    "bridge.check_java_model", fixtureSetup, javaAdapter, true))
                    .isEqualTo(true);
        }
    }

    private static void assertSingle(EmbeddingResult<float[]> result, float value, boolean usage) {
        assertThat(result.getEmbeddings()).containsExactly(value);
        assertUsage(result, usage);
    }

    private static void assertBatch(
            EmbeddingResult<List<float[]>> result, List<Float> values, boolean usage) {
        assertThat(result.getEmbeddings()).hasSize(values.size());
        for (int i = 0; i < values.size(); i++) {
            assertThat(result.getEmbeddings().get(i)).containsExactly(values.get(i));
        }
        assertUsage(result, usage);
    }

    private static void assertUsage(EmbeddingResult<?> result, boolean usage) {
        if (usage) {
            assertThat(result.getTokenUsage()).isNotNull();
            assertThat(result.getTokenUsage().getPromptTokens()).isEqualTo(7);
            assertThat(result.getTokenUsage().getTotalTokens()).isEqualTo(9);
        } else {
            assertThat(result.getTokenUsage()).isNull();
        }
    }

    /** Public so Pemja can invoke it through the Java wrappers. */
    public static class ModelNameConnection extends BaseEmbeddingModelConnection {
        public ModelNameConnection() {
            super(DESCRIPTOR, null);
        }

        @Override
        public EmbeddingResult<List<float[]>> embed(
                List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
            String model = (String) parameters.get("model");
            return new EmbeddingResult<>(List.of(new float[] {model.length()}), null);
        }
    }

    /** Public so Pemja can invoke it through the Java wrappers. */
    public static class FixtureConnection extends BaseEmbeddingModelConnection {
        public FixtureConnection() {
            super(DESCRIPTOR, null);
        }

        @Override
        public EmbeddingResult<List<float[]>> embed(
                List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
            return new EmbeddingResult<>(
                    blocks.stream()
                            .map(
                                    b ->
                                            new float[] {
                                                b instanceof TextBlock
                                                        ? ((TextBlock) b).getText().length()
                                                        : 9
                                            })
                            .collect(Collectors.toList()),
                    usage(parameters));
        }

        private EmbeddingTokenUsage usage(Map<String, Object> parameters) {
            assertThat(((Number) parameters.get("dimension")).intValue()).isEqualTo(1);
            return Boolean.FALSE.equals(parameters.get("report_usage"))
                    ? null
                    : new EmbeddingTokenUsage(7, 9);
        }
    }

    /** Uses the production setup forwarding and parameter merge implementation. */
    public static class FixtureSetup extends BaseEmbeddingModelSetup {
        public FixtureSetup() {
            super(
                    DESCRIPTOR,
                    TestResourceContexts.fromGetResource((name, type) -> new FixtureConnection()));
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of("dimension", 1, "report_usage", true);
        }
    }
}
