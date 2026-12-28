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

package org.apache.flink.agenticstreams.api.yaml.spec;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class YamlAgentsDocumentTest {
    private static final ObjectMapper M = YamlMapper.create();

    @ParameterizedTest
    @ValueSource(strings = {"", "hooks: []\n", "    hook_bindings: []\n"})
    void singleAgentOnly(String hooks) throws Exception {
        YamlAgentsDocument doc =
                M.readValue("agents:\n  - name: a\n" + hooks, YamlAgentsDocument.class);
        assertThat(doc.getAgents()).hasSize(1);
        assertThat(doc.getActions()).isEmpty();
        assertThat(doc.getHooks()).isEmpty();
        assertThat(doc.getAgents().get(0).getHooks()).isEmpty();
        assertThat(doc.getAgents().get(0).getHookBindings()).isEmpty();
        assertThat(doc.getChatModelConnections()).isEmpty();
    }

    @Test
    void sharedSectionsAtFileLevel() throws Exception {
        String yaml =
                "agents:\n  - name: a\n"
                        + "chat_model_connections:\n  - name: shared\n    clazz: x.Y\n"
                        + "actions:\n  - name: shared_a\n    function: pkg:fn\n"
                        + "    trigger_conditions: [input]\n";
        YamlAgentsDocument doc = M.readValue(yaml, YamlAgentsDocument.class);
        assertThat(doc.getChatModelConnections()).hasSize(1);
        assertThat(doc.getActions()).hasSize(1);
        assertThat(doc.getActions().get(0).getName()).isEqualTo("shared_a");
    }

    @Test
    void emptyToolHooksAreAllowed() throws Exception {
        ToolSpec tool =
                M.readValue(
                        "name: search\nfunction: pkg:search\npre_hooks: []\npost_hooks: []",
                        ToolSpec.class);
        assertThat(tool.getPreHooks()).isEmpty();
        assertThat(tool.getPostHooks()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pre_hooks", "post_hooks"})
    void rejectsNullToolHookName(String field) {
        String yaml = "name: search\nfunction: pkg:search\n" + field + ": [null]";
        assertThatThrownBy(() -> M.readValue(yaml, ToolSpec.class))
                .isInstanceOf(JsonMappingException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pre_hooks", "post_hooks"})
    void sharedToolCannotBindHooks(String field) {
        String yaml =
                "tools:\n  - name: search\n    function: pkg:search\n    " + field + ": [audit]\n";
        assertThatThrownBy(() -> M.readValue(yaml, YamlAgentsDocument.class))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Top-level tool 'search' cannot bind hooks");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pre_hooks", "post_hooks"})
    void sharedChatModelCannotBindHooks(String field) {
        String yaml =
                "chat_model_setups:\n  - name: model\n    clazz: ollama\n    "
                        + field
                        + ": [audit]\n";
        assertThatThrownBy(() -> M.readValue(yaml, YamlAgentsDocument.class))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Top-level model 'model' cannot bind hooks");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{tools: []}",
                "{tools: search}",
                "{tools: [' ']}",
                "{tools_matching: '['}",
                "{mcp_tools: {server: ''}}",
                "{mcp_tools: {server: git, pattern: null}}",
                "{mcp_tools: {server: git, typo: 'a.*'}}",
                "{tools: '*', tools_matching: '.*'}"
            })
    void rejectsInvalidHookTargets(String target) {
        String yaml =
                "agents:\n  - name: a\n    hook_bindings:\n      - target: "
                        + target
                        + "\n        hook_point: pre_call\n        hooks: [audit]\n";
        assertThatThrownBy(() -> M.readValue(yaml, YamlAgentsDocument.class))
                .hasMessageContaining("target");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "{chat_models: '*'} | {\"resource_type\":\"chat_model\"}",
                "{chat_models: [a, b]} | {\"resource_type\":\"chat_model\",\"names\":[\"a\",\"b\"]}",
                "{chat_models_matching: 'a.*'} | {\"resource_type\":\"chat_model\",\"pattern\":\"a.*\"}",
                "{tools: '*'} | {\"resource_type\":\"tool\"}",
                "{tools: [a, b]} | {\"resource_type\":\"tool\",\"names\":[\"a\",\"b\"]}",
                "{tools_matching: 'a.*'} | {\"resource_type\":\"tool\",\"pattern\":\"a.*\"}",
                "{mcp_tools: {server: git}} | {\"resource_type\":\"tool\",\"mcp_server\":\"git\"}",
                "{mcp_tools: {server: git, pattern: 'a.*'}} | {\"resource_type\":\"tool\",\"mcp_server\":\"git\",\"pattern\":\"a.*\"}"
            })
    void convertsYamlTargetsToPlanFields(String yaml, String json) throws Exception {
        HookTargetSpec spec = M.readValue(yaml, HookTargetSpec.class);
        ObjectMapper mapper = new ObjectMapper();
        assertThat(mapper.readTree(json)).isEqualTo(mapper.valueToTree(spec.toHookTarget()));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{hook_point: pre_call, hooks: [audit]}",
                "{target: {chat_models: '*'}, hook_point: pre_call, hooks: [audit]}",
                "{target: {tools: '*'}, hook_point: post_chat, hooks: [audit]}",
                "{target: {tools: '*'}, hook_point: other, hooks: [audit]}",
                "{target: {tools: '*'}, hook_point: pre_call, hooks: []}",
                "{target: {tools: '*'}, hook_point: pre_call, hooks: [' ']}"
            })
    void rejectsInvalidHookBindings(String yaml) {
        assertThatThrownBy(() -> M.readValue(yaml, HookBindingSpec.class))
                .isInstanceOf(JsonMappingException.class);
    }

    @Test
    void infraOnlyFile() throws Exception {
        YamlAgentsDocument doc =
                M.readValue(
                        "chat_model_connections:\n  - name: x\n    clazz: ollama\n",
                        YamlAgentsDocument.class);
        assertThat(doc.getAgents()).isEmpty();
        assertThat(doc.getChatModelConnections()).hasSize(1);
    }
}
