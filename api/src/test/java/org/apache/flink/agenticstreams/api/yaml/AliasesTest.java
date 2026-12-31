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

package org.apache.flink.agenticstreams.api.yaml;

import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.event.DecisionRequestEvent;
import org.apache.flink.agenticstreams.api.event.DecisionResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AliasesTest {

    @Test
    void resolveEventTypeHits() {
        assertThat(Aliases.resolveEventType("input")).isEqualTo(InputEvent.EVENT_TYPE);
        assertThat(Aliases.resolveEventType("output")).isEqualTo(OutputEvent.EVENT_TYPE);
        assertThat(Aliases.resolveEventType("decision_request"))
                .isEqualTo(DecisionRequestEvent.EVENT_TYPE);
        assertThat(Aliases.resolveEventType("decision_response"))
                .isEqualTo(DecisionResponseEvent.EVENT_TYPE);
        assertThat(Aliases.resolveEventType("chat_request")).isEqualTo(ChatRequestEvent.EVENT_TYPE);
        assertThat(Aliases.resolveEventType("chat_response"))
                .isEqualTo(ChatResponseEvent.EVENT_TYPE);
    }

    @Test
    void resolveEventTypeMissPassesThrough() {
        assertThat(Aliases.resolveEventType("_already_qualified_event"))
                .isEqualTo("_already_qualified_event");
    }

    @Test
    void clazzAliasJavaBucket() {
        String fqn =
                Aliases.resolveClazz("ollama", ResourceType.CHAT_MODEL_CONNECTION, Language.JAVA);
        assertThat(fqn).isEqualTo(ResourceName.ChatModel.OLLAMA_CONNECTION);
    }

    @Test
    void clazzAliasPythonBucket() {
        String fqn =
                Aliases.resolveClazz("ollama", ResourceType.CHAT_MODEL_CONNECTION, Language.PYTHON);
        assertThat(fqn).isEqualTo(ResourceName.ChatModel.Python.OLLAMA_CONNECTION);
    }

    @Test
    void clazzAliasCoversPythonMediaAndRerank() {
        assertThat(
                        Aliases.resolveClazz(
                                "dashscope", ResourceType.MEDIA_MODEL_CONNECTION, Language.PYTHON))
                .isEqualTo(ResourceName.MediaModel.Python.DASHSCOPE_CONNECTION);
        assertThat(
                        Aliases.resolveClazz(
                                "dashscope", ResourceType.RERANK_MODEL_CONNECTION, Language.PYTHON))
                .isEqualTo(ResourceName.RerankModel.Python.DASHSCOPE_CONNECTION);
        assertThat(Aliases.resolveClazz("dashscope", ResourceType.RERANK_MODEL, Language.PYTHON))
                .isEqualTo(ResourceName.RerankModel.Python.DASHSCOPE_SETUP);

        for (String alias :
                new String[] {
                    "dashscope_tts", "dashscope_asr", "dashscope_image", "dashscope_video"
                }) {
            assertThatThrownBy(
                            () ->
                                    Aliases.resolveClazz(
                                            alias, ResourceType.MEDIA_MODEL, Language.JAVA))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Unknown Java alias '" + alias + "' for media_model");
            assertThat(Aliases.resolveClazz(alias, ResourceType.MEDIA_MODEL, Language.PYTHON))
                    .startsWith(
                            "flink_agentic_streams.integrations.media_models.dashscope_media_model.DashScope")
                    .endsWith("ModelSetup");
        }
        assertThat(Aliases.resolveClazz("dashscope_tts", ResourceType.MEDIA_MODEL, Language.PYTHON))
                .isEqualTo(ResourceName.MediaModel.Python.DASHSCOPE_SPEECH_SYNTHESIS_SETUP);
        assertThat(Aliases.resolveClazz("dashscope_asr", ResourceType.MEDIA_MODEL, Language.PYTHON))
                .isEqualTo(ResourceName.MediaModel.Python.DASHSCOPE_TRANSCRIPTION_SETUP);
        assertThat(
                        Aliases.resolveClazz(
                                "dashscope_image", ResourceType.MEDIA_MODEL, Language.PYTHON))
                .isEqualTo(ResourceName.MediaModel.Python.DASHSCOPE_IMAGE_GENERATION_SETUP);
        assertThat(
                        Aliases.resolveClazz(
                                "dashscope_video", ResourceType.MEDIA_MODEL, Language.PYTHON))
                .isEqualTo(ResourceName.MediaModel.Python.DASHSCOPE_VIDEO_GENERATION_SETUP);
    }

    @Test
    void clazzAliasCoversPythonMCPServer() {
        String fqn = Aliases.resolveClazz("mcp", ResourceType.MCP_SERVER, Language.PYTHON);
        assertThat(fqn).isEqualTo("flink_agentic_streams.integrations.mcp.mcp.MCPServer");
    }

    @Test
    void clazzAliasCoversJavaMCPServer() {
        String fqn = Aliases.resolveClazz("mcp", ResourceType.MCP_SERVER, Language.JAVA);
        assertThat(fqn).isEqualTo("org.apache.flink.agenticstreams.integrations.mcp.MCPServer");
    }

    @Test
    void clazzAliasCoversChatModelJavaGeminiAndAzureOpenAI() {
        String geminiConn =
                Aliases.resolveClazz("gemini", ResourceType.CHAT_MODEL_CONNECTION, Language.JAVA);
        assertThat(geminiConn).isEqualTo(ResourceName.ChatModel.GEMINI_CONNECTION);
        String geminiSetup = Aliases.resolveClazz("gemini", ResourceType.CHAT_MODEL, Language.JAVA);
        assertThat(geminiSetup).isEqualTo(ResourceName.ChatModel.GEMINI_SETUP);
        String azureOpenAIConn =
                Aliases.resolveClazz(
                        "azure_openai", ResourceType.CHAT_MODEL_CONNECTION, Language.JAVA);
        assertThat(azureOpenAIConn).isEqualTo(ResourceName.ChatModel.AZURE_OPENAI_CONNECTION);
        String azureOpenAISetup =
                Aliases.resolveClazz("azure_openai", ResourceType.CHAT_MODEL, Language.JAVA);
        assertThat(azureOpenAISetup).isEqualTo(ResourceName.ChatModel.AZURE_OPENAI_SETUP);
    }

    @Test
    void clazzAliasCoversEmbeddingModelOpenAIInBothLanguages() {
        assertThat(
                        Aliases.resolveClazz(
                                "openai", ResourceType.EMBEDDING_MODEL_CONNECTION, Language.JAVA))
                .isEqualTo(ResourceName.EmbeddingModel.OPENAI_CONNECTION);
        assertThat(Aliases.resolveClazz("openai", ResourceType.EMBEDDING_MODEL, Language.JAVA))
                .isEqualTo(ResourceName.EmbeddingModel.OPENAI_SETUP);
        assertThat(
                        Aliases.resolveClazz(
                                "openai", ResourceType.EMBEDDING_MODEL_CONNECTION, Language.PYTHON))
                .isEqualTo(ResourceName.EmbeddingModel.Python.OPENAI_CONNECTION);
    }

    @Test
    void clazzAliasCoversVectorStoreJavaAndPython() {
        String opensearch =
                Aliases.resolveClazz("opensearch", ResourceType.VECTOR_STORE, Language.JAVA);
        assertThat(opensearch).isEqualTo(ResourceName.VectorStore.OPENSEARCH_VECTOR_STORE);
        String s3Vectors =
                Aliases.resolveClazz("s3_vectors", ResourceType.VECTOR_STORE, Language.JAVA);
        assertThat(s3Vectors).isEqualTo(ResourceName.VectorStore.S3_VECTORS_VECTOR_STORE);
        String milvus = Aliases.resolveClazz("milvus", ResourceType.VECTOR_STORE, Language.JAVA);
        assertThat(milvus).isEqualTo(ResourceName.VectorStore.MILVUS_VECTOR_STORE);
        String pgvector =
                Aliases.resolveClazz("pgvector", ResourceType.VECTOR_STORE, Language.JAVA);
        assertThat(pgvector).isEqualTo(ResourceName.VectorStore.PGVECTOR_VECTOR_STORE);
        String mem0 = Aliases.resolveClazz("mem0", ResourceType.VECTOR_STORE, Language.PYTHON);
        assertThat(mem0).isEqualTo(ResourceName.VectorStore.Python.MEM0_VECTOR_STORE);
    }

    @Test
    void clazzAliasCoversChatModelVLLMInBothLanguages() {
        String javaConn =
                Aliases.resolveClazz("vllm", ResourceType.CHAT_MODEL_CONNECTION, Language.JAVA);
        assertThat(javaConn).isEqualTo(ResourceName.ChatModel.VLLM_CONNECTION);
        String javaSetup = Aliases.resolveClazz("vllm", ResourceType.CHAT_MODEL, Language.JAVA);
        assertThat(javaSetup).isEqualTo(ResourceName.ChatModel.VLLM_SETUP);
        String pythonConn =
                Aliases.resolveClazz("vllm", ResourceType.CHAT_MODEL_CONNECTION, Language.PYTHON);
        assertThat(pythonConn).isEqualTo(ResourceName.ChatModel.Python.VLLM_CONNECTION);
        String pythonSetup = Aliases.resolveClazz("vllm", ResourceType.CHAT_MODEL, Language.PYTHON);
        assertThat(pythonSetup).isEqualTo(ResourceName.ChatModel.Python.VLLM_SETUP);
    }

    @Test
    void resolvesLiteLLMRouterPythonResources() {
        assertThat(
                        Aliases.resolveClazz(
                                "litellm_router",
                                ResourceType.CHAT_MODEL_CONNECTION,
                                Language.PYTHON))
                .isEqualTo(ResourceName.ChatModel.Python.LITELLM_ROUTER_CONNECTION);
        assertThat(Aliases.resolveClazz("litellm_router", ResourceType.CHAT_MODEL, Language.PYTHON))
                .isEqualTo(ResourceName.ChatModel.Python.LITELLM_ROUTER_SETUP);
    }

    @Test
    void watsonxAliasesResolveForJavaAndPython() {
        assertThat(
                        Aliases.resolveClazz(
                                "watsonx", ResourceType.CHAT_MODEL_CONNECTION, Language.JAVA))
                .isEqualTo(ResourceName.ChatModel.WATSONX_CONNECTION);
        assertThat(Aliases.resolveClazz("watsonx", ResourceType.CHAT_MODEL, Language.JAVA))
                .isEqualTo(ResourceName.ChatModel.WATSONX_SETUP);
        assertThat(
                        Aliases.resolveClazz(
                                "watsonx", ResourceType.CHAT_MODEL_CONNECTION, Language.PYTHON))
                .isEqualTo(ResourceName.ChatModel.Python.WATSONX_CONNECTION);
        assertThat(Aliases.resolveClazz("watsonx", ResourceType.CHAT_MODEL, Language.PYTHON))
                .isEqualTo(ResourceName.ChatModel.Python.WATSONX_SETUP);
    }

    @Test
    void clazzAliasCoversModelRouterInBothLanguages() {
        assertThat(Aliases.resolveClazz("router", ResourceType.MODEL_ROUTER, Language.JAVA))
                .isEqualTo(ResourceName.ModelRouter.MODEL_ROUTER);
        assertThat(Aliases.resolveClazz("router", ResourceType.MODEL_ROUTER, Language.PYTHON))
                .isEqualTo(ResourceName.ModelRouter.Python.MODEL_ROUTER);
        assertThatThrownBy(
                        () ->
                                Aliases.resolveClazz(
                                        "model_router", ResourceType.MODEL_ROUTER, Language.JAVA))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown Java alias 'model_router' for model_router");
        assertThatThrownBy(
                        () ->
                                Aliases.resolveClazz(
                                        "model_router", ResourceType.MODEL_ROUTER, Language.PYTHON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown Python alias 'model_router' for model_router");
    }

    @Test
    void clazzAliasForOtherLanguageIsRejected() {
        assertThatThrownBy(
                        () ->
                                Aliases.resolveClazz(
                                        "dashscope",
                                        ResourceType.CHAT_MODEL_CONNECTION,
                                        Language.JAVA))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown Java alias 'dashscope' for chat_model_connection");
        assertThatThrownBy(
                        () ->
                                Aliases.resolveClazz(
                                        "gemini",
                                        ResourceType.CHAT_MODEL_CONNECTION,
                                        Language.PYTHON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown Python alias 'gemini' for chat_model_connection");
    }

    @Test
    void clazzAliasTypoIsRejected() {
        assertThatThrownBy(
                        () ->
                                Aliases.resolveClazz(
                                        "ollmaa",
                                        ResourceType.CHAT_MODEL_CONNECTION,
                                        Language.PYTHON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown Python alias 'ollmaa' for chat_model_connection");
    }

    @Test
    void clazzAliasMissPassesThrough() {
        String fqn =
                Aliases.resolveClazz(
                        "com.example.MyChat", ResourceType.CHAT_MODEL_CONNECTION, Language.JAVA);
        assertThat(fqn).isEqualTo("com.example.MyChat");
    }

    @Test
    void customPythonClassPassesThrough() {
        assertThat(
                        Aliases.resolveClazz(
                                "custom.models.Chat", ResourceType.CHAT_MODEL, Language.PYTHON))
                .isEqualTo("custom.models.Chat");
    }
}
