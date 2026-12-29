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
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.event.DecisionResponseEvent;
import org.apache.flink.agenticstreams.api.function.JavaFunction;
import org.apache.flink.agenticstreams.api.function.PythonFunction;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.FunctionTool;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader.LoadedFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class YamlLoaderBuildAgentsTest {

    private static final Path FIXTURES = Paths.get("src/test/resources/yaml/fixtures");

    @Test
    void singleAgent() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURES.resolve("single_agent.yaml"));
        assertThat(out.getAgents()).containsOnlyKeys("incrementer");
        Agent agent = out.getAgents().get("incrementer");

        var actions = agent.getActions();
        var entry = actions.get("increment");
        assertThat(entry.f0).containsExactly(InputEvent.EVENT_TYPE);
        assertThat(entry.f1).isInstanceOf(JavaFunction.class);
        JavaFunction jf = (JavaFunction) entry.f1;
        assertThat(jf.getQualName())
                .isEqualTo("org.apache.flink.agenticstreams.api.yaml.LoaderTargets");
        assertThat(jf.getMethodName()).isEqualTo("increment");
        // Action parameter types default to (Event, RunnerContext) regardless of YAML hint.
        assertThat(jf.getParameterTypes())
                .containsExactly(
                        "org.apache.flink.agenticstreams.api.Event",
                        "org.apache.flink.agenticstreams.api.context.RunnerContext");
    }

    @Test
    void resolveEventAliasAndClazzAlias() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURES.resolve("with_descriptors.yaml"));
        Agent agent = out.getAgents().get("chat_agent");

        assertThat(agent.getActions().get("increment").f0).containsExactly(InputEvent.EVENT_TYPE);
        assertThat(agent.getActions().get("decrement").f0)
                .containsExactly(ChatResponseEvent.EVENT_TYPE);

        ResourceDescriptor d =
                (ResourceDescriptor)
                        agent.getResources()
                                .get(ResourceType.CHAT_MODEL_CONNECTION)
                                .get("ollama_conn");
        assertThat(d.getClazz()).contains("OllamaChatModelConnection");
        assertThat(d.getInitialArguments())
                .containsEntry("host", "http://localhost:11434")
                .containsEntry("timeout", 30);
    }

    @Test
    void toolsAndPrompts() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURES.resolve("with_tools_and_prompts.yaml"));
        Agent agent = out.getAgents().get("tool_agent");
        assertThat(agent.getHookBindings()).isEmpty();

        FunctionTool tool =
                (FunctionTool) agent.getResources().get(ResourceType.TOOL).get("notify");
        assertThat(tool.getFunc()).isInstanceOf(JavaFunction.class);

        Prompt p1 = (Prompt) agent.getResources().get(ResourceType.PROMPT).get("text_prompt");
        assertThat(p1.formatString(Map.of("name", "x"))).isEqualTo("hello x");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pre_hooks", "post_hooks"})
    void rejectsBlankToolHookName(String field, @TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("blank_hook.yaml");
        Files.writeString(
                file,
                "agents:\n  - name: a\n    tools:\n      - name: search\n"
                        + "        function: pkg:search\n        "
                        + field
                        + ": [' ']\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'hooks' must be a non-blank string");
    }

    @Test
    void mediaModelConnectionsSupportAgentAndSharedPythonResources() {
        LoadedFile out =
                YamlLoader.buildAgents(FIXTURES.resolve("with_media_model_connections.yaml"));
        Object own =
                out.getAgents()
                        .get("media_agent")
                        .getResources()
                        .get(ResourceType.MEDIA_MODEL_CONNECTION)
                        .get("own_media");
        Object shared =
                out.getSharedResources()
                        .get(ResourceType.MEDIA_MODEL_CONNECTION)
                        .get("shared_media");

        for (Object resource : new Object[] {own, shared}) {
            assertThat(resource).isInstanceOf(PythonResourceDescriptor.class);
            ResourceDescriptor descriptor = (ResourceDescriptor) resource;
            assertThat(descriptor.getModule())
                    .isEqualTo(
                            "flink_agentic_streams.integrations.media_models.dashscope_media_model");
            assertThat(descriptor.getClazz()).isEqualTo("DashScopeMediaModelConnection");
            assertThat(descriptor.getInitialArguments())
                    .containsExactlyEntriesOf(Map.of("timeout", 12));
        }
    }

    @Test
    void mediaModelSetupsSupportAgentSharedPythonAndJavaResources(@TempDir Path tmp)
            throws Exception {
        Path file = tmp.resolve("media_setups.yaml");
        Files.writeString(
                file,
                "media_model_connections:\n"
                        + "  - name: shared_media\n"
                        + "    clazz: dashscope\n"
                        + "media_model_setups:\n"
                        + "  - name: shared_narrator\n"
                        + "    clazz: dashscope_tts\n"
                        + "    connection: shared_media\n"
                        + "    model: cosyvoice-v3-plus\n"
                        + "    voice: longanyang\n"
                        + "agents:\n"
                        + "  - name: media_agent\n"
                        + "    media_model_setups:\n"
                        + "      - name: poster_image\n"
                        + "        clazz: dashscope_image\n"
                        + "        connection: shared_media\n"
                        + "        model: qwen-image-3.0\n"
                        + "      - name: java_video\n"
                        + "        clazz: com.example.CustomVideoSetup\n"
                        + "        type: java\n"
                        + "        connection: shared_media\n"
                        + "        model: wan2.7-i2v\n");

        LoadedFile out = YamlLoader.buildAgents(file);
        ResourceDescriptor sharedNarrator =
                (ResourceDescriptor)
                        out.getSharedResources()
                                .get(ResourceType.MEDIA_MODEL)
                                .get("shared_narrator");
        assertThat(sharedNarrator).isInstanceOf(PythonResourceDescriptor.class);
        assertThat(sharedNarrator.getModule())
                .isEqualTo("flink_agentic_streams.integrations.media_models.dashscope_media_model");
        assertThat(sharedNarrator.getClazz()).isEqualTo("DashScopeSpeechSynthesisModelSetup");
        assertThat(sharedNarrator.getInitialArguments())
                .containsEntry("connection", "shared_media")
                .containsEntry("voice", "longanyang");

        Map<String, Object> agentSetups =
                out.getAgents().get("media_agent").getResources().get(ResourceType.MEDIA_MODEL);
        ResourceDescriptor poster = (ResourceDescriptor) agentSetups.get("poster_image");
        assertThat(poster).isInstanceOf(PythonResourceDescriptor.class);
        assertThat(poster.getClazz()).isEqualTo("DashScopeImageGenerationModelSetup");

        ResourceDescriptor javaVideo = (ResourceDescriptor) agentSetups.get("java_video");
        assertThat(javaVideo).isNotInstanceOf(PythonResourceDescriptor.class);
        assertThat(javaVideo.getLanguage()).isEqualTo("java");
        assertThat(javaVideo.getClazz()).isEqualTo("com.example.CustomVideoSetup");
    }

    @ParameterizedTest
    @CsvSource({"python", "java"})
    void descriptorReadsDatesAndBase60IntegersAsStrings(String language, @TempDir Path tmp)
            throws Exception {
        Path file = tmp.resolve("scalars.yaml");
        Files.writeString(
                file,
                "chat_model_connections:\n"
                        + "  - name: custom\n"
                        + "    clazz: example.Custom\n"
                        + "    type: "
                        + language
                        + "\n"
                        + "    api_version: 2024-02-01\n"
                        + "    released: 2024-02-01T10:00:00Z\n"
                        + "    window: 12:30\n"
                        + "    count: 0x1F\n"
                        + "    weight: 0.5\n"
                        + "    enabled: true\n");

        ResourceDescriptor descriptor =
                (ResourceDescriptor)
                        YamlLoader.buildAgents(file)
                                .getSharedResources()
                                .get(ResourceType.CHAT_MODEL_CONNECTION)
                                .get("custom");

        assertThat(descriptor.getInitialArguments())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "api_version",
                                "2024-02-01",
                                "released",
                                "2024-02-01T10:00:00Z",
                                "window",
                                "12:30",
                                "count",
                                31,
                                "weight",
                                0.5,
                                "enabled",
                                true));
    }

    @Test
    void rerankModelsSupportAgentAndSharedPythonResources() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURES.resolve("with_rerank_models.yaml"));
        for (String scope : new String[] {"own", "shared"}) {
            var resources =
                    scope.equals("own")
                            ? out.getAgents().get("rerank_agent").getResources()
                            : out.getSharedResources();
            Object connection =
                    resources.get(ResourceType.RERANK_MODEL_CONNECTION).get(scope + "_connection");
            Object setup = resources.get(ResourceType.RERANK_MODEL).get(scope + "_ranker");
            assertThat(connection).isInstanceOf(PythonResourceDescriptor.class);
            assertThat(setup).isInstanceOf(PythonResourceDescriptor.class);
            ResourceDescriptor client = (ResourceDescriptor) connection;
            ResourceDescriptor ranker = (ResourceDescriptor) setup;
            assertThat(client.getClazz()).isEqualTo("DashScopeRerankModelConnection");
            assertThat(client.getInitialArguments())
                    .containsExactlyEntriesOf(Map.of("timeout", 12));
            assertThat(ranker.getModule())
                    .isEqualTo(
                            "flink_agentic_streams.integrations.rerank_models.dashscope_rerank_model");
            assertThat(ranker.getClazz()).isEqualTo("DashScopeRerankModelSetup");
            assertThat(ranker.getInitialArguments())
                    .containsExactlyInAnyOrderEntriesOf(
                            Map.of("connection", scope + "_connection", "model", "qwen3-rerank"));
        }
    }

    @Test
    void decisionModelsSupportAgentAndSharedPythonResources() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURES.resolve("with_decision_models.yaml"));
        Agent agent = out.getAgents().get("decision_agent");

        ResourceDescriptor ownConnection =
                (ResourceDescriptor)
                        agent.getResources()
                                .get(ResourceType.DECISION_MODEL_CONNECTION)
                                .get("own_connection");
        assertThat(ownConnection).isInstanceOf(PythonResourceDescriptor.class);
        assertThat(ownConnection.getModule())
                .isEqualTo(
                        "flink_agentic_streams.integrations.decision_models.openai_decision_model");
        assertThat(ownConnection.getClazz()).isEqualTo("OpenAIDecisionModelConnection");
        assertThat(ownConnection.getInitialArguments())
                .containsExactlyEntriesOf(Map.of("timeout", 30));

        ResourceDescriptor ownModel =
                (ResourceDescriptor)
                        agent.getResources().get(ResourceType.DECISION_MODEL).get("own_model");
        assertThat(ownModel).isInstanceOf(PythonResourceDescriptor.class);
        assertThat(ownModel.getModule())
                .isEqualTo(
                        "flink_agentic_streams.integrations.decision_models.openai_decision_model");
        assertThat(ownModel.getClazz()).isEqualTo("OpenAIDecisionModelSetup");
        assertThat(ownModel.getInitialArguments())
                .hasSize(2)
                .containsEntry("connection", "own_connection")
                .containsEntry("model", "decision-model");

        ResourceDescriptor sharedConnection =
                (ResourceDescriptor)
                        out.getSharedResources()
                                .get(ResourceType.DECISION_MODEL_CONNECTION)
                                .get("shared_connection");
        assertThat(sharedConnection).isInstanceOf(PythonResourceDescriptor.class);
        assertThat(sharedConnection.getModule())
                .isEqualTo(
                        "flink_agentic_streams.integrations.decision_models.typesafe_decision_model");
        assertThat(sharedConnection.getClazz()).isEqualTo("TypeSafeDecisionModelConnection");
        assertThat(sharedConnection.getInitialArguments())
                .containsExactlyEntriesOf(Map.of("base_url", "https://decision.example"));

        ResourceDescriptor sharedModel =
                (ResourceDescriptor)
                        out.getSharedResources()
                                .get(ResourceType.DECISION_MODEL)
                                .get("shared_model");
        assertThat(sharedModel).isInstanceOf(PythonResourceDescriptor.class);
        assertThat(sharedModel.getModule())
                .isEqualTo(
                        "flink_agentic_streams.integrations.decision_models.typesafe_decision_model");
        assertThat(sharedModel.getClazz()).isEqualTo("TypeSafeDecisionModelSetup");
        assertThat(sharedModel.getInitialArguments())
                .hasSize(2)
                .containsEntry("connection", "shared_connection")
                .containsEntry("model", "jev-latest");
        assertThat(agent.getActions().get("consume").f0)
                .containsExactly(DecisionResponseEvent.EVENT_TYPE);
    }

    @ParameterizedTest
    @CsvSource({
        "decision_model_connections,decision_model_connection",
        "decision_model_setups,decision_model"
    })
    void decisionModelJavaDeclarationsLoadCustomImplementations(
            String section, String resourceType, @TempDir Path tmp) throws Exception {
        Path file = tmp.resolve(section + ".yaml");
        Files.writeString(
                file,
                String.format(
                        "%s:\n  - name: dm\n    clazz: com.example.CustomDecision\n"
                                + "    type: java\n",
                        section));

        ResourceDescriptor descriptor =
                (ResourceDescriptor)
                        YamlLoader.buildAgents(file)
                                .getSharedResources()
                                .get(ResourceType.fromValue(resourceType))
                                .get("dm");
        assertThat(descriptor.getClazz()).isEqualTo("com.example.CustomDecision");
        assertThat(descriptor.getInitialArguments()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "chat_model_connections,chat_model_connection,dashscope",
        "chat_model_connections,chat_model_connection,openai",
        "embedding_model_connections,embedding_model_connection,dashscope",
        "vector_stores,vector_store,chroma"
    })
    void javaDeclarationsRejectAliasesThatResolveOnlyInPython(
            String section, String resourceType, String alias, @TempDir Path tmp) throws Exception {
        Path file = tmp.resolve(section + ".yaml");
        Files.writeString(
                file,
                String.format("%s:%n  - name: x%n    type: java%n    clazz: %s%n", section, alias));

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown Java alias '" + alias + "' for " + resourceType);
    }

    @ParameterizedTest
    @CsvSource({
        "chat_model_connections,chat_model_connection",
        "embedding_model_connections,embedding_model_connection",
        "vector_stores,vector_store"
    })
    void declarationsRejectUnknownAliases(String section, String resourceType, @TempDir Path tmp)
            throws Exception {
        Path file = tmp.resolve(section + "-unknown.yaml");
        Files.writeString(
                file,
                String.format("%s:%n  - name: x%n    type: java%n    clazz: ollmaa%n", section));

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown Java alias 'ollmaa' for " + resourceType);
    }

    @ParameterizedTest
    @CsvSource({
        "chat_model_connections,chat_model_connection,gemini",
        "embedding_model_connections,embedding_model_connection,bedrock",
        "vector_stores,vector_store,elasticsearch"
    })
    void pythonDeclarationsRejectAliasesThatResolveOnlyInJava(
            String section, String resourceType, String alias, @TempDir Path tmp) throws Exception {
        Path file = tmp.resolve(section + ".yaml");
        Files.writeString(
                file,
                String.format(
                        "%s:%n  - name: x%n    type: python%n    clazz: %s%n", section, alias));

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown Python alias '" + alias + "' for " + resourceType);
    }

    @ParameterizedTest
    @CsvSource({
        "chat_model_connections,chat_model_connection",
        "embedding_model_connections,embedding_model_connection",
        "vector_stores,vector_store"
    })
    void javaDeclarationsAcceptCustomFullyQualifiedClasses(
            String section, String resourceType, @TempDir Path tmp) throws Exception {
        Path file = tmp.resolve(section + ".yaml");
        Files.writeString(
                file,
                String.format(
                        "%s:%n  - name: x%n    type: java%n"
                                + "    clazz: com.example.CustomJavaResource%n",
                        section));

        ResourceDescriptor descriptor =
                (ResourceDescriptor)
                        YamlLoader.buildAgents(file)
                                .getSharedResources()
                                .get(ResourceType.fromValue(resourceType))
                                .get("x");
        assertThat(descriptor.getClazz()).isEqualTo("com.example.CustomJavaResource");
    }

    @Test
    void mcpServersSupportAgentAndSharedPythonResources(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("mcp.yaml");
        Files.writeString(
                file,
                "mcp_servers:\n"
                        + "  - name: shared_mcp\n"
                        + "    clazz: mcp\n"
                        + "    endpoint: http://127.0.0.1:8000/mcp\n"
                        + "agents:\n"
                        + "  - name: a\n"
                        + "    mcp_servers:\n"
                        + "      - name: local_mcp\n"
                        + "        clazz: mcp\n"
                        + "        type: python\n"
                        + "        endpoint: http://127.0.0.1:8001/mcp\n");

        LoadedFile out = YamlLoader.buildAgents(file);
        for (ResourceDescriptor descriptor :
                new ResourceDescriptor[] {
                    (ResourceDescriptor)
                            out.getSharedResources().get(ResourceType.MCP_SERVER).get("shared_mcp"),
                    (ResourceDescriptor)
                            out.getAgents()
                                    .get("a")
                                    .getResources()
                                    .get(ResourceType.MCP_SERVER)
                                    .get("local_mcp")
                }) {
            // The loader resolves the alias directly to the built-in Python implementation,
            // because `type` already fixes the language.
            assertThat(descriptor).isInstanceOf(PythonResourceDescriptor.class);
            assertThat(descriptor.getModule() + "." + descriptor.getClazz())
                    .isEqualTo("flink_agentic_streams.integrations.mcp.mcp.MCPServer");
        }
    }

    @Test
    void mcpServersSupportAgentAndSharedJavaResources(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("mcp-java.yaml");
        Files.writeString(
                file,
                "mcp_servers:\n"
                        + "  - name: shared_mcp\n"
                        + "    clazz: mcp\n"
                        + "    type: java\n"
                        + "    endpoint: http://127.0.0.1:8000/mcp\n"
                        + "agents:\n"
                        + "  - name: a\n"
                        + "    mcp_servers:\n"
                        + "      - name: local_mcp\n"
                        + "        clazz: mcp\n"
                        + "        type: java\n"
                        + "        endpoint: http://127.0.0.1:8001/mcp\n");

        LoadedFile out = YamlLoader.buildAgents(file);
        for (ResourceDescriptor descriptor :
                new ResourceDescriptor[] {
                    (ResourceDescriptor)
                            out.getSharedResources().get(ResourceType.MCP_SERVER).get("shared_mcp"),
                    (ResourceDescriptor)
                            out.getAgents()
                                    .get("a")
                                    .getResources()
                                    .get(ResourceType.MCP_SERVER)
                                    .get("local_mcp")
                }) {
            // The loader resolves the alias directly to the built-in Java implementation,
            // because `type` already fixes the language.
            assertThat(descriptor.getLanguage()).isEqualTo("java");
            assertThat(descriptor.getModule()).isEmpty();
            assertThat(descriptor.getClazz())
                    .isEqualTo("org.apache.flink.agenticstreams.integrations.mcp.MCPServer");
        }
    }

    @Test
    void sharedSectionsExposedSeparatelyFromAgents() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURES.resolve("with_shared.yaml"));

        assertThat(out.getSharedResources().get(ResourceType.CHAT_MODEL_CONNECTION))
                .containsKey("shared_conn");
        assertThat(out.getSharedActions()).containsKey("shared_inc");

        // buildAgents does not merge shared actions into agents — that's loadYaml's job.
        Agent a1 = out.getAgents().get("a1");
        assertThat(a1.getActions()).doesNotContainKey("shared_inc").containsKey("own_dec");
    }

    @Test
    void duplicateAgentInFile() {
        assertThatThrownBy(() -> YamlLoader.buildAgents(FIXTURES.resolve("dup_agent.yaml")))
                .hasMessageContaining("dup");
    }

    @Test
    void skillsPerAgentAndShared() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURES.resolve("with_skills.yaml"));
        Agent agent = out.getAgents().get("skills_agent");
        Skills own = (Skills) agent.getResources().get(ResourceType.SKILLS).get("agent_skills");
        assertThat(own.getSources())
                .containsExactly(new SkillSourceSpec("local", Map.of("path", "./agent_skill_dir")));

        Skills shared =
                (Skills) out.getSharedResources().get(ResourceType.SKILLS).get("shared_skills");
        assertThat(shared.getSources())
                .containsExactly(
                        new SkillSourceSpec("local", Map.of("path", "./shared_skill_dir")),
                        new SkillSourceSpec("local", Map.of("path", "./more")));
    }

    @Test
    void rejectsPlainHttpSkillUrlDuringLoading(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plain_http_skill.yaml");
        Files.writeString(
                file,
                "skills:\n"
                        + "  - name: invalid\n"
                        + "    urls: [http://example.com/skills.zip]\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .hasMessageContaining("Plain HTTP skill URLs are disabled by default");
    }

    @Test
    void rejectsPlainHttpStructuredSkillUrlDuringLoading(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plain_http_structured_skill.yaml");
        Files.writeString(
                file,
                "skills:\n"
                        + "  - name: invalid\n"
                        + "    url_sources:\n"
                        + "      - url: http://example.com/skills.zip\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .hasMessageContaining("Plain HTTP skill URLs are disabled by default");
    }

    @Test
    void rejectsMalformedSkillDigestDuringLoading(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("malformed_skill_digest.yaml");
        Files.writeString(
                file,
                "skills:\n"
                        + "  - name: invalid\n"
                        + "    url_sources:\n"
                        + "      - url: https://example.com/skills.zip\n"
                        + "        sha256: invalid\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .hasMessageContaining("sha256 must contain exactly 64 hexadecimal characters");
    }

    @Test
    void rejectsNullAllowInsecureHttpDuringLoading(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("null_allow_insecure_http.yaml");
        Files.writeString(
                file,
                "skills:\n"
                        + "  - name: invalid\n"
                        + "    url_sources:\n"
                        + "      - url: https://example.com/skills.zip\n"
                        + "        allow_insecure_http: null\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .rootCause()
                .hasMessageContaining("allow_insecure_http");
    }

    @Test
    void actionDefaultsToPython(@TempDir Path tmp) throws Exception {
        // Action with no `type:` field defaults to Python (host-neutral default — matches the
        // Python loader so the same YAML behaves identically on either side).
        Path file = tmp.resolve("py_default.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: act\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n");
        LoadedFile out = YamlLoader.buildAgents(file);
        var entry = out.getAgents().get("a").getActions().get("act");
        assertThat(entry.f1).isInstanceOf(PythonFunction.class);
        PythonFunction pf = (PythonFunction) entry.f1;
        assertThat(pf.getModule()).isEqualTo("pkg.mod");
        assertThat(pf.getQualName()).isEqualTo("fn");
    }

    @Test
    void preservesRawTriggerEntries(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("raw_trigger_conditions.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: act\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions:\n"
                        + "          - input\n"
                        + "          - input\n"
                        + "          - \"type == '_input_event'\"\n"
                        + "          - ' score > 1 '\n"
                        + "          - 'type =='\n");

        var definition = YamlLoader.buildAgents(file).getAgents().get("a").getActions().get("act");
        assertThat(definition.f0)
                .containsExactly(
                        InputEvent.EVENT_TYPE,
                        InputEvent.EVENT_TYPE,
                        "type == '_input_event'",
                        " score > 1 ",
                        "type ==");
    }

    @Test
    void resolvesOnlyCompleteEventAliases(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("complete_alias_entries.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: act\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions:\n"
                        + "          - input\n"
                        + "          - \"attributes.kind == 'input'\"\n"
                        + "          - \"'input'\"\n");

        var definition = YamlLoader.buildAgents(file).getAgents().get("a").getActions().get("act");
        assertThat(definition.f0)
                .containsExactly(InputEvent.EVENT_TYPE, "attributes.kind == 'input'", "'input'");
    }

    @Test
    void rejectsMissingOrEmptyConditions(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("deferred_trigger_validation.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: missing\n"
                        + "        function: pkg.mod:fn\n"
                        + "        type: python\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .rootCause()
                .hasMessageContaining("trigger_conditions");

        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: empty\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: []\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .rootCause()
                .hasMessageContaining("trigger_conditions")
                .hasMessageContaining("at least one");
    }

    @Test
    void rejectsNullOrBlankConditionEntry(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("invalid_trigger_condition.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: invalid_entries\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: ['  ', null]\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .rootCause()
                .hasMessageContaining("trigger_conditions")
                .hasMessageContaining("entry #1")
                .hasMessageContaining("non-blank string");
    }

    @Test
    void rejectsNonStringCondition(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("non_string_trigger_condition.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: invalid\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [true]\n");

        assertThatThrownBy(() -> YamlLoader.buildAgents(file))
                .rootCause()
                .hasMessageContaining("trigger_conditions")
                .hasMessageContaining("entry #1")
                .hasMessageContaining("string");
    }

    @Test
    void preservesYamlActionOrder(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("ordered_actions.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: first\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n"
                        + "      - name: second\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n"
                        + "      - name: third\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n"
                        + "      - name: fourth\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n");

        assertThat(YamlLoader.buildAgents(file).getAgents().get("a").getActions().keySet())
                .containsExactly("first", "second", "third", "fourth");
    }
}
