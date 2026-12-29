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
package org.apache.flink.agenticstreams.resource.test;

import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.junit.jupiter.api.Test;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;
import pemja.core.object.PyObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests that a prompt resolved through the Python resource adapter formats its messages.
 *
 * <p>The wrapper the adapter hands to Python cannot format on the Java instance, because building
 * the call needs a class handle that Pemja resolves through the JVM system class loader. The
 * wrapper therefore hands that same instance back to the bridge, which resolves the role and maps
 * the messages. This test resolves a prompt through the production path, formats it with a real
 * Pemja interpreter, and checks that formatting did not resolve the prompt a second time.
 */
public class JavaPromptBridgeTest {

    private static final String BRIDGE_MODULE = "java_prompt_bridge";

    @Test
    void formatsMessagesForAPromptResolvedThroughTheAdapter() throws Exception {
        PythonInterpreterConfig config =
                PythonInterpreterConfig.newBuilder()
                        .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                        .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                        .addPythonPaths(repositoryRoot().resolve("python").toString())
                        .build();
        PythonInterpreter interpreter = new PythonInterpreter(config);
        try (PythonInterpreterManager manager =
                new PythonInterpreterManager(interpreter, () -> new PythonInterpreter(config))) {
            // The bridge resolves entry points in the interpreter's own namespace, so the
            // helper has to be imported there before it can be invoked by name.
            manager.exec("from flink_agentic_streams.runtime.tests import java_prompt_bridge");
            SinglePromptContext context =
                    new SinglePromptContext("ask_sum", Prompt.fromText("sum {a} and {b}"));
            JavaResourceAdapter adapter =
                    new JavaResourceAdapter(
                            context, Thread.currentThread().getContextClassLoader());
            try (PyObject prompt =
                    (PyObject)
                            manager.invoke(
                                    "python_java_utils.from_java_prompt",
                                    adapter.getResource("ask_sum", "prompt"),
                                    adapter)) {
                List<Map<String, Object>> messages =
                        formatMessages(manager, prompt, "user", Map.of("a", "3", "b", "4"));

                assertThat(messages).hasSize(1);
                assertThat(messages.get(0)).containsEntry("role", "user");
                assertThat(messages.get(0).get("blocks").toString()).contains("sum 3 and 4");
                // One lookup for getResource, none for formatting: the wrapper holds the
                // instance instead of naming it again.
                assertThat(context.lookups()).isEqualTo(1);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> formatMessages(
            PythonInterpreterManager manager,
            Object prompt,
            String roleValue,
            Map<String, String> variables) {
        return (List<Map<String, Object>>)
                manager.invoke(BRIDGE_MODULE + ".format_messages", prompt, roleValue, variables);
    }

    /** Resolves the one prompt this test declares, counting how often it is asked. */
    private static final class SinglePromptContext implements ResourceContext {

        private final String name;
        private final Prompt prompt;
        private int lookups;

        private SinglePromptContext(String name, Prompt prompt) {
            this.name = name;
            this.prompt = prompt;
        }

        private int lookups() {
            return lookups;
        }

        @Override
        public Resource getResource(String requestedName, ResourceType type) {
            if (type == ResourceType.PROMPT && name.equals(requestedName)) {
                lookups++;
                return prompt;
            }
            throw new IllegalArgumentException(
                    "No resource named " + requestedName + " of " + type);
        }

        @Override
        public Tool getSubagentTool(String subagentName) {
            throw new UnsupportedOperationException("No subagents in this context.");
        }

        @Override
        public String generateAvailableSkillsPrompt(List<String> skillNames) {
            return "";
        }

        @Override
        public List<String> getSkillDirs(List<String> skillNames) {
            return List.of();
        }
    }

    private static Path repositoryRoot() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("python/flink_agentic_streams"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        return root;
    }
}
