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

package org.apache.flink.agents.api.yaml.spec;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agents.api.annotation.Internal;

import java.util.Collections;
import java.util.List;

/** Top-level YAML document. */
@JsonIgnoreProperties(ignoreUnknown = false)
@Internal
public final class YamlAgentsDocument {
    private final List<AgentSpec> agents;
    private final List<PromptSpec> prompts;
    private final List<HookSpec> hooks;
    private final List<ToolSpec> tools;
    private final List<SkillsSpec> skills;
    private final List<ActionSpec> actions;
    private final List<DescriptorSpec> chatModelConnections;
    private final List<DescriptorSpec> chatModelSetups;
    private final List<DescriptorSpec> decisionModelConnections;
    private final List<DescriptorSpec> decisionModelSetups;
    private final List<DescriptorSpec> embeddingModelConnections;
    private final List<DescriptorSpec> embeddingModelSetups;
    private final List<DescriptorSpec> vectorStores;
    private final List<DescriptorSpec> mediaModelConnections;
    private final List<DescriptorSpec> mediaModelSetups;
    private final List<DescriptorSpec> rerankModelConnections;
    private final List<DescriptorSpec> rerankModelSetups;
    private final List<DescriptorSpec> mcpServers;
    private final List<DescriptorSpec> modelRouters;
    private final List<DescriptorSpec> subagents;

    public YamlAgentsDocument(
            List<AgentSpec> agents,
            List<PromptSpec> prompts,
            List<ToolSpec> tools,
            List<SkillsSpec> skills,
            List<ActionSpec> actions,
            List<DescriptorSpec> chatModelConnections,
            List<DescriptorSpec> chatModelSetups,
            List<DescriptorSpec> decisionModelConnections,
            List<DescriptorSpec> decisionModelSetups,
            List<DescriptorSpec> embeddingModelConnections,
            List<DescriptorSpec> embeddingModelSetups,
            List<DescriptorSpec> vectorStores,
            List<DescriptorSpec> mediaModelConnections,
            List<DescriptorSpec> mediaModelSetups,
            List<DescriptorSpec> rerankModels,
            List<DescriptorSpec> mcpServers,
            List<DescriptorSpec> modelRouters,
            List<DescriptorSpec> subagents) {
        this(
                agents,
                prompts,
                null,
                tools,
                skills,
                actions,
                chatModelConnections,
                chatModelSetups,
                decisionModelConnections,
                decisionModelSetups,
                embeddingModelConnections,
                embeddingModelSetups,
                vectorStores,
                mediaModelConnections,
                mediaModelSetups,
                rerankModels,
                mcpServers,
                modelRouters,
                subagents);
    }

    @JsonCreator
    public YamlAgentsDocument(
            @JsonProperty("agents") List<AgentSpec> agents,
            @JsonProperty("prompts") List<PromptSpec> prompts,
            @JsonProperty("hooks") List<HookSpec> hooks,
            @JsonProperty("tools") List<ToolSpec> tools,
            @JsonProperty("skills") List<SkillsSpec> skills,
            @JsonProperty("actions") List<ActionSpec> actions,
            @JsonProperty("chat_model_connections") List<DescriptorSpec> chatModelConnections,
            @JsonProperty("chat_model_setups") List<DescriptorSpec> chatModelSetups,
            @JsonProperty("decision_model_connections")
                    List<DescriptorSpec> decisionModelConnections,
            @JsonProperty("decision_model_setups") List<DescriptorSpec> decisionModelSetups,
            @JsonProperty("embedding_model_connections")
                    List<DescriptorSpec> embeddingModelConnections,
            @JsonProperty("embedding_model_setups") List<DescriptorSpec> embeddingModelSetups,
            @JsonProperty("vector_stores") List<DescriptorSpec> vectorStores,
            @JsonProperty("media_model_connections") List<DescriptorSpec> mediaModelConnections,
            @JsonProperty("media_model_setups") List<DescriptorSpec> mediaModelSetups,
            @JsonProperty("rerank_model_connections") List<DescriptorSpec> rerankModelConnections,
            @JsonProperty("rerank_model_setups") List<DescriptorSpec> rerankModelSetups,
            @JsonProperty("mcp_servers") List<DescriptorSpec> mcpServers,
            @JsonProperty("model_routers") List<DescriptorSpec> modelRouters,
            @JsonProperty("subagents") List<DescriptorSpec> subagents) {
        this.agents = orEmpty(agents);
        this.prompts = orEmpty(prompts);
        this.hooks = orEmpty(hooks);
        this.tools = orEmpty(tools);
        for (ToolSpec tool : this.tools) {
            if (!tool.getPreHooks().isEmpty() || !tool.getPostHooks().isEmpty()) {
                throw new IllegalArgumentException(
                        "Top-level tool '"
                                + tool.getName()
                                + "' cannot bind hooks. Declare the binding on the agent.");
            }
        }
        this.skills = orEmpty(skills);
        this.actions = orEmpty(actions);
        this.chatModelConnections = orEmpty(chatModelConnections);
        this.chatModelSetups = orEmpty(chatModelSetups);
        this.decisionModelConnections = orEmpty(decisionModelConnections);
        this.decisionModelSetups = orEmpty(decisionModelSetups);
        this.embeddingModelConnections = orEmpty(embeddingModelConnections);
        this.embeddingModelSetups = orEmpty(embeddingModelSetups);
        this.vectorStores = orEmpty(vectorStores);
        this.mediaModelConnections = orEmpty(mediaModelConnections);
        this.mediaModelSetups = orEmpty(mediaModelSetups);
        this.rerankModelConnections = orEmpty(rerankModelConnections);
        this.rerankModelSetups = orEmpty(rerankModelSetups);
        this.mcpServers = orEmpty(mcpServers);
        this.modelRouters = orEmpty(modelRouters);
        this.subagents = orEmpty(subagents);
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? Collections.emptyList() : list;
    }

    public List<AgentSpec> getAgents() {
        return agents;
    }

    public List<PromptSpec> getPrompts() {
        return prompts;
    }

    public List<HookSpec> getHooks() {
        return hooks;
    }

    public List<ToolSpec> getTools() {
        return tools;
    }

    public List<SkillsSpec> getSkills() {
        return skills;
    }

    public List<ActionSpec> getActions() {
        return actions;
    }

    public List<DescriptorSpec> getChatModelConnections() {
        return chatModelConnections;
    }

    public List<DescriptorSpec> getChatModelSetups() {
        return chatModelSetups;
    }

    public List<DescriptorSpec> getDecisionModelConnections() {
        return decisionModelConnections;
    }

    public List<DescriptorSpec> getDecisionModelSetups() {
        return decisionModelSetups;
    }

    public List<DescriptorSpec> getEmbeddingModelConnections() {
        return embeddingModelConnections;
    }

    public List<DescriptorSpec> getEmbeddingModelSetups() {
        return embeddingModelSetups;
    }

    public List<DescriptorSpec> getVectorStores() {
        return vectorStores;
    }

    public List<DescriptorSpec> getMediaModelConnections() {
        return mediaModelConnections;
    }

    public List<DescriptorSpec> getMediaModelSetups() {
        return mediaModelSetups;
    }

    public List<DescriptorSpec> getRerankModelConnections() {
        return rerankModelConnections;
    }

    public List<DescriptorSpec> getRerankModelSetups() {
        return rerankModelSetups;
    }

    public List<DescriptorSpec> getMcpServers() {
        return mcpServers;
    }

    public List<DescriptorSpec> getModelRouters() {
        return modelRouters;
    }

    public List<DescriptorSpec> getSubagents() {
        return subagents;
    }
}
