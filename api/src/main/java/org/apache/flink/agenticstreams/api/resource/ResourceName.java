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

package org.apache.flink.agenticstreams.api.resource;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;

/**
 * Resource implementation names for use in {@link ResourceDescriptor}. Within a resource group,
 * Java names are declared directly and Python names in a nested {@code Python} class.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * // Java implementation
 * ResourceName.ChatModel.OLLAMA_CONNECTION
 * ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP
 *
 * // Python implementation
 * ResourceName.ChatModel.Python.OLLAMA_CONNECTION
 * }</pre>
 */
@Stable(since = ApiVersions.V1_0_0)
public final class ResourceName {

    private ResourceName() {}

    // ==================== ChatModel ====================
    public static final class ChatModel {

        // Anthropic
        @Stable(since = ApiVersions.V1_0_0)
        public static final String ANTHROPIC_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.anthropic.AnthropicChatModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String ANTHROPIC_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.anthropic.AnthropicChatModelSetup";

        // Bedrock
        @Stable(since = ApiVersions.V1_0_0)
        public static final String BEDROCK_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.bedrock.BedrockChatModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String BEDROCK_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.bedrock.BedrockChatModelSetup";

        // Gemini
        @Stable(since = ApiVersions.V1_0_0)
        public static final String GEMINI_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.gemini.GeminiChatModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String GEMINI_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.gemini.GeminiChatModelSetup";

        // Ollama
        @Stable(since = ApiVersions.V1_0_0)
        public static final String OLLAMA_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.ollama.OllamaChatModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String OLLAMA_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.ollama.OllamaChatModelSetup";

        // OpenAI
        @Stable(since = ApiVersions.V1_0_0)
        public static final String OPENAI_COMPLETIONS_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAICompletionsConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String OPENAI_COMPLETIONS_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAICompletionsSetup";

        // OpenAI Responses API
        @Stable(since = ApiVersions.V1_0_0)
        public static final String OPENAI_RESPONSES_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAIResponsesModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String OPENAI_RESPONSES_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAIResponsesModelSetup";

        // Azure OpenAI
        @Stable(since = ApiVersions.V1_0_0)
        public static final String AZURE_OPENAI_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.openai.AzureOpenAIChatModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String AZURE_OPENAI_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.openai.AzureOpenAIChatModelSetup";

        // vLLM (OpenAI-compatible)
        @Stable(since = ApiVersions.V1_0_0)
        public static final String VLLM_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.openai.VLLMChatModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String VLLM_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.openai.VLLMChatModelSetup";

        // IBM watsonx.ai
        @Stable(since = ApiVersions.V1_0_0)
        public static final String WATSONX_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxChatModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String WATSONX_SETUP =
                "org.apache.flink.agenticstreams.integrations.chatmodels.watsonx.WatsonxChatModelSetup";

        /** Python implementations of ChatModel. */
        public static final class Python {

            // Anthropic
            @Stable(since = ApiVersions.V1_0_0)
            public static final String ANTHROPIC_CONNECTION =
                    "flink_agentic_streams.integrations.chat_models.anthropic.anthropic_chat_model.AnthropicChatModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String ANTHROPIC_SETUP =
                    "flink_agentic_streams.integrations.chat_models.anthropic.anthropic_chat_model.AnthropicChatModelSetup";

            // Azure OpenAI
            @Stable(since = ApiVersions.V1_0_0)
            public static final String AZURE_OPENAI_CONNECTION =
                    "flink_agentic_streams.integrations.chat_models.azure.azure_openai_chat_model.AzureOpenAIChatModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String AZURE_OPENAI_SETUP =
                    "flink_agentic_streams.integrations.chat_models.azure.azure_openai_chat_model.AzureOpenAIChatModelSetup";

            // Ollama
            @Stable(since = ApiVersions.V1_0_0)
            public static final String OLLAMA_CONNECTION =
                    "flink_agentic_streams.integrations.chat_models.ollama_chat_model.OllamaChatModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String OLLAMA_SETUP =
                    "flink_agentic_streams.integrations.chat_models.ollama_chat_model.OllamaChatModelSetup";

            // OpenAI
            @Stable(since = ApiVersions.V1_0_0)
            public static final String OPENAI_COMPLETIONS_CONNECTION =
                    "flink_agentic_streams.integrations.chat_models.openai.openai_chat_model.OpenAIChatModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String OPENAI_COMPLETIONS_SETUP =
                    "flink_agentic_streams.integrations.chat_models.openai.openai_chat_model.OpenAIChatModelSetup";

            // DashScope
            @Stable(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_CONNECTION =
                    "flink_agentic_streams.integrations.chat_models.dashscope_chat_model.DashScopeChatModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_SETUP =
                    "flink_agentic_streams.integrations.chat_models.dashscope_chat_model.DashScopeChatModelSetup";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String LITELLM_ROUTER_CONNECTION =
                    "flink_agentic_streams.integrations.chat_models.litellm.litellm_chat_model.LiteLLMRouterChatModelConnection";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String LITELLM_ROUTER_SETUP =
                    "flink_agentic_streams.integrations.chat_models.litellm.litellm_chat_model.LiteLLMRouterChatModelSetup";

            // vLLM (OpenAI-compatible)
            @Stable(since = ApiVersions.V1_0_0)
            public static final String VLLM_CONNECTION =
                    "flink_agentic_streams.integrations.chat_models.vllm.vllm_chat_model.VLLMChatModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String VLLM_SETUP =
                    "flink_agentic_streams.integrations.chat_models.vllm.vllm_chat_model.VLLMChatModelSetup";

            // IBM watsonx.ai
            @Stable(since = ApiVersions.V1_0_0)
            public static final String WATSONX_CONNECTION =
                    "flink_agentic_streams.integrations.chat_models.watsonx.watsonx_chat_model.WatsonxChatModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String WATSONX_SETUP =
                    "flink_agentic_streams.integrations.chat_models.watsonx.watsonx_chat_model.WatsonxChatModelSetup";

            private Python() {}
        }

        private ChatModel() {}
    }

    // ==================== DecisionModel ====================
    @Experimental(since = ApiVersions.V1_0_0)
    public static final class DecisionModel {

        /** Python implementations of DecisionModel. */
        public static final class Python {
            @Experimental(since = ApiVersions.V1_0_0)
            public static final String TYPESAFE_CONNECTION =
                    "flink_agentic_streams.integrations.decision_models.typesafe_decision_model.TypeSafeDecisionModelConnection";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String TYPESAFE_SETUP =
                    "flink_agentic_streams.integrations.decision_models.typesafe_decision_model.TypeSafeDecisionModelSetup";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String OPENAI_CONNECTION =
                    "flink_agentic_streams.integrations.decision_models.openai_decision_model.OpenAIDecisionModelConnection";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String OPENAI_SETUP =
                    "flink_agentic_streams.integrations.decision_models.openai_decision_model.OpenAIDecisionModelSetup";

            private Python() {}
        }

        private DecisionModel() {}
    }

    // ==================== EmbeddingModel ====================
    public static final class EmbeddingModel {

        // Ollama
        @Stable(since = ApiVersions.V1_0_0)
        public static final String OLLAMA_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.embeddingmodels.ollama.OllamaEmbeddingModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String OLLAMA_SETUP =
                "org.apache.flink.agenticstreams.integrations.embeddingmodels.ollama.OllamaEmbeddingModelSetup";

        // Bedrock
        @Stable(since = ApiVersions.V1_0_0)
        public static final String BEDROCK_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.embeddingmodels.bedrock.BedrockEmbeddingModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String BEDROCK_SETUP =
                "org.apache.flink.agenticstreams.integrations.embeddingmodels.bedrock.BedrockEmbeddingModelSetup";

        // OpenAI
        @Stable(since = ApiVersions.V1_0_0)
        public static final String OPENAI_CONNECTION =
                "org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingModelConnection";

        @Stable(since = ApiVersions.V1_0_0)
        public static final String OPENAI_SETUP =
                "org.apache.flink.agenticstreams.integrations.embeddingmodels.openai.OpenAIEmbeddingModelSetup";

        /** Python implementations of EmbeddingModel. */
        public static final class Python {

            // Ollama
            @Stable(since = ApiVersions.V1_0_0)
            public static final String OLLAMA_CONNECTION =
                    "flink_agentic_streams.integrations.embedding_models.local.ollama_embedding_model.OllamaEmbeddingModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String OLLAMA_SETUP =
                    "flink_agentic_streams.integrations.embedding_models.local.ollama_embedding_model.OllamaEmbeddingModelSetup";

            // OpenAI
            @Stable(since = ApiVersions.V1_0_0)
            public static final String OPENAI_CONNECTION =
                    "flink_agentic_streams.integrations.embedding_models.openai_embedding_model.OpenAIEmbeddingModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String OPENAI_SETUP =
                    "flink_agentic_streams.integrations.embedding_models.openai_embedding_model.OpenAIEmbeddingModelSetup";

            // DashScope
            @Stable(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_CONNECTION =
                    "flink_agentic_streams.integrations.embedding_models.dashscope_embedding_model.DashScopeEmbeddingModelConnection";

            @Stable(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_SETUP =
                    "flink_agentic_streams.integrations.embedding_models.dashscope_embedding_model.DashScopeEmbeddingModelSetup";

            private Python() {}
        }

        private EmbeddingModel() {}
    }

    /** Language-neutral tool identifiers resolved by the runtime that provides the tool. */
    @Experimental(since = ApiVersions.V1_0_0)
    public static final class Tool {
        public static final String BASH = "BASH_TOOL_PLACEHOLDER";
        public static final String LOAD_SKILL = "LOAD_SKILL_TOOL_PLACEHOLDER";
        public static final String VECTOR_STORE_SEARCH = "VECTOR_STORE_SEARCH_PLACEHOLDER";

        static boolean isPlaceholder(String clazz) {
            return BASH.equals(clazz)
                    || LOAD_SKILL.equals(clazz)
                    || VECTOR_STORE_SEARCH.equals(clazz);
        }

        private Tool() {}
    }

    // ==================== VectorStore ====================
    public static final class VectorStore {

        // Elasticsearch
        @Experimental(since = ApiVersions.V1_0_0)
        public static final String ELASTICSEARCH_VECTOR_STORE =
                "org.apache.flink.agenticstreams.integrations.vectorstores.elasticsearch.ElasticsearchVectorStore";

        // Amazon OpenSearch (Serverless or Service domains)
        @Experimental(since = ApiVersions.V1_0_0)
        public static final String OPENSEARCH_VECTOR_STORE =
                "org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStore";

        // Amazon S3 Vectors
        @Experimental(since = ApiVersions.V1_0_0)
        public static final String S3_VECTORS_VECTOR_STORE =
                "org.apache.flink.agenticstreams.integrations.vectorstores.s3vectors.S3VectorsVectorStore";

        // Milvus
        @Experimental(since = ApiVersions.V1_0_0)
        public static final String MILVUS_VECTOR_STORE =
                "org.apache.flink.agenticstreams.integrations.vectorstores.milvus.MilvusVectorStore";

        // PostgreSQL pgvector
        @Experimental(since = ApiVersions.V1_0_0)
        public static final String PGVECTOR_VECTOR_STORE =
                "org.apache.flink.agenticstreams.integrations.vectorstores.pgvector.PgVectorVectorStore";

        /** Python implementations of VectorStore. */
        public static final class Python {

            // Chroma
            @Experimental(since = ApiVersions.V1_0_0)
            public static final String CHROMA_VECTOR_STORE =
                    "flink_agentic_streams.integrations.vector_stores.chroma.chroma_vector_store.ChromaVectorStore";

            // Mem0 (gateway to Mem0's native vector stores: pgvector, milvus, qdrant, redis, ...)
            @Experimental(since = ApiVersions.V1_0_0)
            public static final String MEM0_VECTOR_STORE =
                    "flink_agentic_streams.integrations.vector_stores.mem0.mem0_vector_store.Mem0VectorStore";

            private Python() {}
        }

        private VectorStore() {}
    }

    // ==================== ModelRouter ====================
    @Experimental(since = ApiVersions.V1_0_0)
    public static final class ModelRouter {

        /**
         * Placeholder that {@code ModelRouter.of(...).build()} and the YAML {@code router} alias
         * put where a descriptor names its class. The router resource lives in the plan module, and
         * the plan names it when it builds the agent plan, as it does for a Java MCP server ({@link
         * ResourceName#MCP_SERVER}).
         */
        public static final String MODEL_ROUTER = "MODEL_ROUTER_PLACEHOLDER";

        /** Python ModelRouter declaration: the same placeholder, named by the Python plan. */
        public static final class Python {

            public static final String MODEL_ROUTER = "MODEL_ROUTER_PLACEHOLDER";

            private Python() {}
        }

        private ModelRouter() {}
    }

    // ==================== MediaModel ====================
    @Experimental(since = ApiVersions.V1_0_0)
    public static final class MediaModel {
        /** Python implementations of MediaModel and MediaModelConnection. */
        public static final class Python {
            // DashScope
            @Experimental(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_CONNECTION =
                    "flink_agentic_streams.integrations.media_models.dashscope_media_model.DashScopeMediaModelConnection";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_SPEECH_SYNTHESIS_SETUP =
                    "flink_agentic_streams.integrations.media_models.dashscope_media_model.DashScopeSpeechSynthesisModelSetup";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_TRANSCRIPTION_SETUP =
                    "flink_agentic_streams.integrations.media_models.dashscope_media_model.DashScopeTranscriptionModelSetup";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_IMAGE_GENERATION_SETUP =
                    "flink_agentic_streams.integrations.media_models.dashscope_media_model.DashScopeImageGenerationModelSetup";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_VIDEO_GENERATION_SETUP =
                    "flink_agentic_streams.integrations.media_models.dashscope_media_model.DashScopeVideoGenerationModelSetup";

            private Python() {}
        }

        private MediaModel() {}
    }

    // ==================== RerankModel ====================
    @Experimental(since = ApiVersions.V1_0_0)
    public static final class RerankModel {
        /** Python implementations of RerankModel. */
        public static final class Python {
            @Experimental(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_CONNECTION =
                    "flink_agentic_streams.integrations.rerank_models.dashscope_rerank_model.DashScopeRerankModelConnection";

            @Experimental(since = ApiVersions.V1_0_0)
            public static final String DASHSCOPE_SETUP =
                    "flink_agentic_streams.integrations.rerank_models.dashscope_rerank_model.DashScopeRerankModelSetup";

            private Python() {}
        }

        private RerankModel() {}
    }

    // ==================== MCP ====================
    /** Placeholder for the implementation selected by the MCP server annotation. */
    @Stable(since = ApiVersions.V1_0_0)
    public static final String MCP_SERVER = "MCP_SERVER_PLACEHOLDER";
}
