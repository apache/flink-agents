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

package org.apache.flink.agents.api.yaml;

import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.event.ContextRetrievalRequestEvent;
import org.apache.flink.agents.api.event.ContextRetrievalResponseEvent;
import org.apache.flink.agents.api.event.DecisionRequestEvent;
import org.apache.flink.agents.api.event.DecisionResponseEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;

import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

/**
 * Static alias tables for the YAML loader.
 *
 * <p>Two tables:
 *
 * <ul>
 *   <li>{@link #EVENT_ALIASES} maps short event names to {@code EVENT_TYPE} constants.
 *   <li>{@link #CLAZZ_ALIASES} maps short provider names to fully-qualified class paths, keyed on
 *       resource type <em>and</em> implementation language so the same alias (e.g. {@code ollama})
 *       can refer to different classes across sections and languages.
 * </ul>
 *
 * <p>A class name that matches an alias resolves to its registered class path. A name containing a
 * dot is treated as a fully-qualified custom class name and passes through unchanged. Any other
 * alias miss is rejected, which catches typos and aliases that belong only to the other language.
 * Java classes in the default package are not supported.
 *
 * <p>The {@code router} alias is the entry that is not a class path: its declaration carries a
 * placeholder ({@code ResourceName.ModelRouter.MODEL_ROUTER}, in both languages), and the plan
 * names the built-in implementation class. The {@code mcp} alias resolves directly to the built-in.
 */
@Internal
public final class Aliases {

    /** Short event alias to fully-qualified {@code EVENT_TYPE} string. */
    public static final Map<String, String> EVENT_ALIASES;

    /** ResourceType to Language to alias to fully-qualified class path. */
    public static final Map<ResourceType, Map<Language, Map<String, String>>> CLAZZ_ALIASES;

    static {
        Map<String, String> ev = new HashMap<>();
        ev.put("input", InputEvent.EVENT_TYPE);
        ev.put("output", OutputEvent.EVENT_TYPE);
        ev.put("chat_request", ChatRequestEvent.EVENT_TYPE);
        ev.put("chat_response", ChatResponseEvent.EVENT_TYPE);
        ev.put("decision_request", DecisionRequestEvent.EVENT_TYPE);
        ev.put("decision_response", DecisionResponseEvent.EVENT_TYPE);
        ev.put("tool_request", ToolRequestEvent.EVENT_TYPE);
        ev.put("tool_response", ToolResponseEvent.EVENT_TYPE);
        ev.put("context_retrieval_request", ContextRetrievalRequestEvent.EVENT_TYPE);
        ev.put("context_retrieval_response", ContextRetrievalResponseEvent.EVENT_TYPE);
        EVENT_ALIASES = Collections.unmodifiableMap(ev);

        Map<ResourceType, Map<Language, Map<String, String>>> ca =
                new EnumMap<>(ResourceType.class);

        // CHAT_MODEL_CONNECTION
        Map<String, String> chatConnJava = new HashMap<>();
        chatConnJava.put("ollama", ResourceName.ChatModel.OLLAMA_CONNECTION);
        chatConnJava.put(
                "openai_completions", ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION);
        chatConnJava.put("openai_responses", ResourceName.ChatModel.OPENAI_RESPONSES_CONNECTION);
        chatConnJava.put("anthropic", ResourceName.ChatModel.ANTHROPIC_CONNECTION);
        chatConnJava.put("gemini", ResourceName.ChatModel.GEMINI_CONNECTION);
        chatConnJava.put("azure_openai", ResourceName.ChatModel.AZURE_OPENAI_CONNECTION);
        chatConnJava.put("bedrock", ResourceName.ChatModel.BEDROCK_CONNECTION);
        chatConnJava.put("vllm", ResourceName.ChatModel.VLLM_CONNECTION);
        chatConnJava.put("watsonx", ResourceName.ChatModel.WATSONX_CONNECTION);
        Map<String, String> chatConnPython = new HashMap<>();
        chatConnPython.put("ollama", ResourceName.ChatModel.Python.OLLAMA_CONNECTION);
        chatConnPython.put("openai", ResourceName.ChatModel.Python.OPENAI_COMPLETIONS_CONNECTION);
        chatConnPython.put("anthropic", ResourceName.ChatModel.Python.ANTHROPIC_CONNECTION);
        chatConnPython.put("dashscope", ResourceName.ChatModel.Python.DASHSCOPE_CONNECTION);
        chatConnPython.put("azure_openai", ResourceName.ChatModel.Python.AZURE_OPENAI_CONNECTION);
        chatConnPython.put(
                "litellm_router", ResourceName.ChatModel.Python.LITELLM_ROUTER_CONNECTION);
        chatConnPython.put("vllm", ResourceName.ChatModel.Python.VLLM_CONNECTION);
        chatConnPython.put("watsonx", ResourceName.ChatModel.Python.WATSONX_CONNECTION);
        ca.put(ResourceType.CHAT_MODEL_CONNECTION, buildLangBuckets(chatConnJava, chatConnPython));

        // CHAT_MODEL
        Map<String, String> chatJava = new HashMap<>();
        chatJava.put("ollama", ResourceName.ChatModel.OLLAMA_SETUP);
        chatJava.put("openai_completions", ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP);
        chatJava.put("openai_responses", ResourceName.ChatModel.OPENAI_RESPONSES_SETUP);
        chatJava.put("anthropic", ResourceName.ChatModel.ANTHROPIC_SETUP);
        chatJava.put("gemini", ResourceName.ChatModel.GEMINI_SETUP);
        chatJava.put("azure_openai", ResourceName.ChatModel.AZURE_OPENAI_SETUP);
        chatJava.put("bedrock", ResourceName.ChatModel.BEDROCK_SETUP);
        chatJava.put("vllm", ResourceName.ChatModel.VLLM_SETUP);
        chatJava.put("watsonx", ResourceName.ChatModel.WATSONX_SETUP);
        Map<String, String> chatPython = new HashMap<>();
        chatPython.put("ollama", ResourceName.ChatModel.Python.OLLAMA_SETUP);
        chatPython.put("openai", ResourceName.ChatModel.Python.OPENAI_COMPLETIONS_SETUP);
        chatPython.put("anthropic", ResourceName.ChatModel.Python.ANTHROPIC_SETUP);
        chatPython.put("dashscope", ResourceName.ChatModel.Python.DASHSCOPE_SETUP);
        chatPython.put("azure_openai", ResourceName.ChatModel.Python.AZURE_OPENAI_SETUP);
        chatPython.put("litellm_router", ResourceName.ChatModel.Python.LITELLM_ROUTER_SETUP);
        chatPython.put("vllm", ResourceName.ChatModel.Python.VLLM_SETUP);
        chatPython.put("watsonx", ResourceName.ChatModel.Python.WATSONX_SETUP);
        ca.put(ResourceType.CHAT_MODEL, buildLangBuckets(chatJava, chatPython));

        // DECISION_MODEL_CONNECTION
        ca.put(
                ResourceType.DECISION_MODEL_CONNECTION,
                buildLangBuckets(
                        Map.of(),
                        Map.of(
                                "typesafe", ResourceName.DecisionModel.Python.TYPESAFE_CONNECTION,
                                "openai", ResourceName.DecisionModel.Python.OPENAI_CONNECTION)));

        // DECISION_MODEL
        ca.put(
                ResourceType.DECISION_MODEL,
                buildLangBuckets(
                        Map.of(),
                        Map.of(
                                "typesafe", ResourceName.DecisionModel.Python.TYPESAFE_SETUP,
                                "openai", ResourceName.DecisionModel.Python.OPENAI_SETUP)));

        // EMBEDDING_MODEL_CONNECTION
        Map<String, String> embConnJava = new HashMap<>();
        embConnJava.put("ollama", ResourceName.EmbeddingModel.OLLAMA_CONNECTION);
        embConnJava.put("bedrock", ResourceName.EmbeddingModel.BEDROCK_CONNECTION);
        embConnJava.put("openai", ResourceName.EmbeddingModel.OPENAI_CONNECTION);
        Map<String, String> embConnPython = new HashMap<>();
        embConnPython.put("ollama", ResourceName.EmbeddingModel.Python.OLLAMA_CONNECTION);
        embConnPython.put("openai", ResourceName.EmbeddingModel.Python.OPENAI_CONNECTION);
        embConnPython.put("dashscope", ResourceName.EmbeddingModel.Python.DASHSCOPE_CONNECTION);
        ca.put(
                ResourceType.EMBEDDING_MODEL_CONNECTION,
                buildLangBuckets(embConnJava, embConnPython));

        // EMBEDDING_MODEL
        Map<String, String> embJava = new HashMap<>();
        embJava.put("ollama", ResourceName.EmbeddingModel.OLLAMA_SETUP);
        embJava.put("bedrock", ResourceName.EmbeddingModel.BEDROCK_SETUP);
        embJava.put("openai", ResourceName.EmbeddingModel.OPENAI_SETUP);
        Map<String, String> embPython = new HashMap<>();
        embPython.put("ollama", ResourceName.EmbeddingModel.Python.OLLAMA_SETUP);
        embPython.put("openai", ResourceName.EmbeddingModel.Python.OPENAI_SETUP);
        embPython.put("dashscope", ResourceName.EmbeddingModel.Python.DASHSCOPE_SETUP);
        ca.put(ResourceType.EMBEDDING_MODEL, buildLangBuckets(embJava, embPython));

        // VECTOR_STORE
        Map<String, String> vsJava = new HashMap<>();
        vsJava.put("elasticsearch", ResourceName.VectorStore.ELASTICSEARCH_VECTOR_STORE);
        vsJava.put("opensearch", ResourceName.VectorStore.OPENSEARCH_VECTOR_STORE);
        vsJava.put("s3_vectors", ResourceName.VectorStore.S3_VECTORS_VECTOR_STORE);
        vsJava.put("milvus", ResourceName.VectorStore.MILVUS_VECTOR_STORE);
        vsJava.put("pgvector", ResourceName.VectorStore.PGVECTOR_VECTOR_STORE);
        Map<String, String> vsPython = new HashMap<>();
        vsPython.put("chroma", ResourceName.VectorStore.Python.CHROMA_VECTOR_STORE);
        vsPython.put("mem0", ResourceName.VectorStore.Python.MEM0_VECTOR_STORE);
        ca.put(ResourceType.VECTOR_STORE, buildLangBuckets(vsJava, vsPython));

        // MEDIA_MODEL
        Map<String, String> mediaPython = new HashMap<>();
        mediaPython.put(
                "dashscope_tts", ResourceName.MediaModel.Python.DASHSCOPE_SPEECH_SYNTHESIS_SETUP);
        mediaPython.put(
                "dashscope_asr", ResourceName.MediaModel.Python.DASHSCOPE_TRANSCRIPTION_SETUP);
        mediaPython.put(
                "dashscope_image", ResourceName.MediaModel.Python.DASHSCOPE_IMAGE_GENERATION_SETUP);
        mediaPython.put(
                "dashscope_video", ResourceName.MediaModel.Python.DASHSCOPE_VIDEO_GENERATION_SETUP);
        ca.put(ResourceType.MEDIA_MODEL, buildLangBuckets(Map.of(), mediaPython));

        // MEDIA_MODEL_CONNECTION
        ca.put(
                ResourceType.MEDIA_MODEL_CONNECTION,
                buildLangBuckets(
                        Map.of(),
                        Map.of("dashscope", ResourceName.MediaModel.Python.DASHSCOPE_CONNECTION)));

        // RERANK_MODEL_CONNECTION
        ca.put(
                ResourceType.RERANK_MODEL_CONNECTION,
                buildLangBuckets(
                        Map.of(),
                        Map.of("dashscope", ResourceName.RerankModel.Python.DASHSCOPE_CONNECTION)));

        // RERANK_MODEL
        ca.put(
                ResourceType.RERANK_MODEL,
                buildLangBuckets(
                        Map.of(),
                        Map.of("dashscope", ResourceName.RerankModel.Python.DASHSCOPE_SETUP)));

        // MCP_SERVER
        ca.put(
                ResourceType.MCP_SERVER,
                buildLangBuckets(
                        Map.of("mcp", "org.apache.flink.agents.integrations.mcp.MCPServer"),
                        Map.of("mcp", "flink_agents.integrations.mcp.mcp.MCPServer")));

        // MODEL_ROUTER. Each loader accepts only its own implementation.
        ca.put(
                ResourceType.MODEL_ROUTER,
                buildLangBuckets(
                        Map.of("router", ResourceName.ModelRouter.MODEL_ROUTER),
                        Map.of("router", ResourceName.ModelRouter.Python.MODEL_ROUTER)));

        CLAZZ_ALIASES = Collections.unmodifiableMap(ca);
    }

    private Aliases() {}

    private static Map<Language, Map<String, String>> buildLangBuckets(
            Map<String, String> javaBucket, Map<String, String> pythonBucket) {
        Map<Language, Map<String, String>> out = new EnumMap<>(Language.class);
        out.put(Language.JAVA, Collections.unmodifiableMap(new HashMap<>(javaBucket)));
        out.put(Language.PYTHON, Collections.unmodifiableMap(new HashMap<>(pythonBucket)));
        return Collections.unmodifiableMap(out);
    }

    /** Look up an event alias; return {@code name} unchanged on miss. */
    public static String resolveEventType(String name) {
        return EVENT_ALIASES.getOrDefault(name, name);
    }

    /**
     * Resolve a YAML {@code clazz} value for {@code (resourceType, language)}.
     *
     * <p>If {@code name} matches an alias, return the mapped class name. Otherwise, if it contains
     * a dot, treat it as a fully-qualified custom class name and pass it through. Otherwise reject
     * it as an unknown alias. This also rejects a short alias registered only for the other
     * language. Java classes in the default package are not supported.
     *
     * @throws IllegalArgumentException if {@code name} is not a known alias and is not
     *     package-qualified
     */
    public static String resolveClazz(String name, ResourceType resourceType, Language language) {
        Map<Language, Map<String, String>> byLang = CLAZZ_ALIASES.get(resourceType);
        Map<String, String> bucket = byLang == null ? null : byLang.get(language);
        String resolved = bucket == null ? null : bucket.get(name);
        if (resolved != null) {
            return resolved;
        }
        if (name != null && name.indexOf('.') >= 0) {
            return name;
        }
        throw new IllegalArgumentException(
                "Unknown "
                        + language.name().charAt(0)
                        + language.name().substring(1).toLowerCase()
                        + " alias '"
                        + name
                        + "' for "
                        + resourceType.getValue());
    }
}
