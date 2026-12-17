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

import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.vectorstores.Document;
import org.apache.flink.agents.plan.resource.python.PythonObjectScope;
import org.apache.flink.agents.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.python.utils.PythonResourceAdapterImpl;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.DataStreamSource;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;
import pemja.core.object.PyObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.resource.test.CrossLanguageTestPreparationUtils.pullModel;
import static org.apache.flink.agents.resource.test.VectorStoreCrossLanguageAgent.OLLAMA_MODEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class VectorStoreCrossLanguageTest {

    private static PythonInterpreterManager createInterpreterManager() {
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
        return new PythonInterpreterManager(
                new PythonInterpreter(config), () -> new PythonInterpreter(config));
    }

    @Test
    void exposesResolvedVectorStoreDefaultsWithoutADescriptor() throws Exception {
        Map<String, Object> args =
                Map.of("collection_name", "articles", "index", "backup", "embedding_model", "emb");
        ResourceType type = ResourceType.VECTOR_STORE;
        ResourceDescriptor milvus =
                new ResourceDescriptor(ResourceName.VectorStore.MILVUS_VECTOR_STORE, args);
        ResourceDescriptor elastic =
                new ResourceDescriptor(ResourceName.VectorStore.ELASTICSEARCH_VECTOR_STORE, args);
        Map<String, ResourceProvider> stores =
                Map.of(
                        "milvus", new JavaResourceProvider("milvus", type, milvus),
                        "elastic", new JavaResourceProvider("elastic", type, elastic));

        try (PythonInterpreterManager manager = createInterpreterManager();
                ResourceCache cache = new ResourceCache(Map.of(type, stores));
                PythonResourceAdapterImpl adapter =
                        new PythonResourceAdapterImpl(cache.getResourceContext(), manager, null);
                PythonObjectScope scope = new PythonObjectScope()) {
            BaseEmbeddingModelSetup model = mock(BaseEmbeddingModelSetup.class);
            when(model.getModel()).thenReturn("test-model");
            cache.put("emb", ResourceType.EMBEDDING_MODEL, model);
            manager.exec("from flink_agents.runtime import python_java_utils");
            adapter.open();
            PyObject wrappedMilvus =
                    scope.own((PyObject) adapter.getResource("milvus", type.getValue()));
            PyObject wrappedElastic =
                    scope.own((PyObject) adapter.getResource("elastic", type.getValue()));

            assertThat(wrappedMilvus.getAttr("collection", String.class)).isEqualTo("articles");
            assertThat(wrappedElastic.getAttr("collection", String.class)).isEqualTo("backup");
            PyObject embedding = scope.own((PyObject) wrappedMilvus.getAttr("embedding_model"));
            assertThat(embedding.getAttr("model", String.class)).isEqualTo("test-model");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void preservesQueryScoresAcrossTheDocumentBridge() throws Exception {
        try (PythonInterpreterManager manager = createInterpreterManager();
                PythonObjectScope scope = new PythonObjectScope()) {
            manager.exec("from flink_agents.runtime import python_java_utils");
            PythonResourceAdapterImpl adapter = new PythonResourceAdapterImpl(null, manager, null);
            List<Document> hits =
                    List.of(
                            new Document("zero", Map.of(), null, null, 0.0f),
                            new Document("negative", Map.of(), "n", null, -0.5f),
                            new Document("unscored", Map.of(), "u"));
            List<PyObject> pythonHits = scope.own((List<PyObject>) adapter.toPythonDocuments(hits));
            assertThat(adapter.fromPythonDocuments(pythonHits)).containsExactlyElementsOf(hits);
        }
    }

    @ParameterizedTest
    @CsvSource({"JAVA, false", "JAVA, true", "PYTHON, false", "PYTHON, true"})
    @Timeout(120)
    public void testVectorStoreIntegration(String embeddingType, boolean ragAsync)
            throws Exception {
        pullModel(OLLAMA_MODEL);
        System.setProperty("EMBEDDING_TYPE", embeddingType);

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);

        final DataStreamSource<String> inputStream =
                env.fromData("What is Apache Flink", "What is ChromaDB");

        final AgentsExecutionEnvironment agentEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agentEnv.getConfig().set(AgentExecutionOptions.RAG_ASYNC, ragAsync);
        agentEnv.getConfig().set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2);

        final DataStream<Object> outputStream =
                agentEnv.fromDataStream(inputStream, (KeySelector<String, String>) value -> value)
                        .apply(new VectorStoreCrossLanguageAgent())
                        .toDataStream();

        final CloseableIterator<Object> results = outputStream.collectAsync();

        agentEnv.execute();

        try (results) {
            checkResult(results);
            checkResult(results);
            Assertions.assertFalse(results.hasNext(), "Unexpected extra retrieval response");
        }
    }

    @SuppressWarnings("unchecked")
    private void checkResult(CloseableIterator<Object> results) {
        Assertions.assertTrue(
                results.hasNext(), "No output received from VectorStoreIntegrationAgent");

        Object obj = results.next();
        Assertions.assertInstanceOf(Map.class, obj, "Output must be a Map");

        java.util.Map<String, Object> res = (java.util.Map<String, Object>) obj;
        Assertions.assertEquals("PASSED", res.get("test_status"));

        Object count = res.get("retrieved_count");
        Assertions.assertNotNull(count, "retrieved_count must exist");
        if (count instanceof Number) {
            Assertions.assertTrue(((Number) count).intValue() >= 1, "retrieved_count must be >= 1");
        }

        Object preview = res.get("first_doc_preview");
        Assertions.assertTrue(
                preview instanceof String && !((String) preview).trim().isEmpty(),
                "first_doc_preview must be a non-empty string");

        Object firstId = res.get("first_doc_id");
        if (firstId != null) {
            Assertions.assertTrue(
                    firstId instanceof String && !((String) firstId).trim().isEmpty(),
                    "first_doc_id when present must be a non-empty string");
        }
    }
}
