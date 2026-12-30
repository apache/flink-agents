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

import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.function.JavaFunction;
import org.apache.flink.agenticstreams.api.function.PythonFunction;
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookContext;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.FunctionTool;
import org.apache.flink.agenticstreams.api.tools.ToolParameterInjection;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader.LoadedFile;
import org.apache.flink.agenticstreams.api.yaml.spec.YamlMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Loads a Python-authored YAML fixture verbatim through the Java loader and confirms it builds a
 * working Agent tree. With the host-neutral Python default for {@code type:}, the same file behaves
 * identically on either side: omitted {@code type:} fields are interpreted as Python on both
 * loaders.
 */
class YamlPythonFixtureParityTest {

    private static final Path FIXTURE =
            Path.of("src/test/resources/yaml/python-parity/yaml_test_agent.yaml");

    static String[] invalidDeclarations() throws IOException {
        return YamlMapper.create()
                .readValue(
                        FIXTURE.resolveSibling("invalid_declarations.yaml").toFile(),
                        String[].class);
    }

    @ParameterizedTest
    @MethodSource("invalidDeclarations")
    void rejectsInvalidDeclaration(String yaml, @TempDir Path dir) throws IOException {
        Path input = Files.writeString(dir.resolve("agent.yaml"), yaml);
        assertThatThrownBy(() -> YamlLoader.buildAgents(input))
                .isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void acceptsOmittedEmptyAndNullableFields() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURE.resolveSibling("optional_fields.yaml"));
        Agent agent = out.getAgents().get("123");
        assertThat(agent).isNotNull();
        assertThat(agent.getHookBindings()).isEmpty();

        Prompt prompt = (Prompt) agent.getResources().get(ResourceType.PROMPT).get("p");
        assertThat(prompt.formatString(Map.of())).isEqualTo("true");

        Hook hook = (Hook) agent.getResources().get(ResourceType.HOOK).get("audit");
        assertThat(((JavaFunction) hook.getFunc()).getParameterTypes())
                .containsExactly(HookContext.class.getName());

        FunctionTool tool = (FunctionTool) agent.getResources().get(ResourceType.TOOL).get("t");
        assertThat(tool.getInjectedArgs())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "tenant_id", ToolParameterInjection.fromSensoryMemory("tenant_id"),
                                "account", ToolParameterInjection.fromConfig("account"),
                                "request", ToolParameterInjection.fromSensoryMemory("request"),
                                "history", ToolParameterInjection.fromShortTermMemory("history")));
    }

    @Test
    void buildsPythonAuthoredYamlVerbatim() {
        LoadedFile out = YamlLoader.buildAgents(FIXTURE);

        Agent agent = out.getAgents().get("yaml_test_agent");
        assertThat(agent).isNotNull();

        // Action `function:` with no `type:` lands as a PythonFunction (no parameter_types needed).
        PythonFunction processInput = (PythonFunction) agent.getActions().get("process_input").f1;
        assertThat(processInput.getQualName()).isEqualTo("process_input");

        // Tool `function:` with no `type:` lands as a PythonFunction-backed FunctionTool.
        FunctionTool stockTool =
                (FunctionTool) agent.getResources().get(ResourceType.TOOL).get("get_stock");
        assertThat(stockTool.getFunc()).isInstanceOf(PythonFunction.class);

        // Descriptor `clazz: ollama` with no `type:` declares the actual Python class.
        Object connection =
                agent.getResources()
                        .get(ResourceType.CHAT_MODEL_CONNECTION)
                        .get("ollama_connection");
        assertThat(connection).isInstanceOf(ResourceDescriptor.class);
        ResourceDescriptor descriptor = (ResourceDescriptor) connection;
        assertThat(descriptor.getClazz()).isEqualTo("OllamaChatModelConnection");
        assertThat(descriptor.getInitialArguments()).doesNotContainKey("pythonClazz");
    }
}
