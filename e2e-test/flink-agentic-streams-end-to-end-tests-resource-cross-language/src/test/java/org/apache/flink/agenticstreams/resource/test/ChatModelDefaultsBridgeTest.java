/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.flink.agenticstreams.resource.test;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.integrations.chatmodels.openai.OpenAICompletionsSetup;
import org.apache.flink.agenticstreams.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonResourceAdapterImpl;
import org.junit.jupiter.api.Test;
import pemja.core.PythonInterpreter;
import pemja.core.PythonInterpreterConfig;
import pemja.core.object.PyObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Exercises model defaults and overrides through both real chat setup bridges. */
public class ChatModelDefaultsBridgeTest {
    @Test
    void defaultsAndOverridesSurviveBothBridges() throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("python/flink_agentic_streams"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        PythonInterpreterConfig config =
                PythonInterpreterConfig.newBuilder()
                        .setExcType(PythonInterpreterConfig.ExecType.MULTI_THREAD)
                        .setPythonExec(System.getenv().getOrDefault("PYTHON_EXECUTABLE", "python3"))
                        .addPythonPaths(root.resolve("python").toString())
                        .build();
        // Initialize Mockito before Pemja starts Python to avoid Byte Buddy attachment failures.
        Tool tool = mock(Tool.class);
        PythonInterpreter interpreter = new PythonInterpreter(config);
        try (PythonInterpreterManager manager =
                new PythonInterpreterManager(interpreter, () -> new PythonInterpreter(config))) {
            interpreter.exec("from flink_agentic_streams.runtime import python_java_utils");
            interpreter.exec(
                    "from flink_agentic_streams.runtime.tests import chat_model_defaults_bridge as bridge");
            JavaResourceAdapter javaAdapter =
                    new JavaResourceAdapter(null, getClass().getClassLoader());
            PythonResourceAdapterImpl pythonAdapter = new PythonResourceAdapterImpl(null, manager);
            for (String mode : new String[] {"omitted", "null", "explicit"}) {
                Map<String, Object> arguments = new HashMap<>();
                arguments.put("connection", "connection");
                if (!mode.equals("omitted")) {
                    arguments.put("model", mode.equals("explicit") ? "custom-model" : null);
                }
                String expected = mode.equals("explicit") ? "custom-model" : "gpt-6-luna";
                FixtureSetup javaSetup = new FixtureSetup(arguments, tool);
                assertThat(javaSetup.getModel()).isEqualTo(expected);
                assertThat(
                                interpreter.invoke(
                                        "bridge.check_java_setup",
                                        javaSetup,
                                        javaAdapter,
                                        expected))
                        .isEqualTo(true);
                assertThat(javaSetup.getParameters()).containsEntry("model", expected);

                PythonChatModelSetup pythonSetup =
                        new PythonChatModelSetup(
                                pythonAdapter,
                                (PyObject) interpreter.invoke("bridge.create_setup", mode),
                                new ResourceDescriptor("fixture", arguments),
                                null);
                try {
                    pythonSetup.open();
                    assertThat(pythonSetup.getModel()).isEqualTo(expected);
                    List<ChatMessage> messages = List.of(ChatMessage.user("hello"));
                    List<ChatMessage> rendered =
                            pythonSetup.renderPrompt(messages, Map.of("task", "review"));
                    assertThat(rendered)
                            .extracting(ChatMessage::getText)
                            .containsExactly("review", "example", "hello");
                    assertThat(
                                    pythonSetup
                                            .chat(
                                                    ChatRequest.builder()
                                                            .messages(rendered)
                                                            .promptArgs(null)
                                                            .schemaInstruction("schema")
                                                            .build())
                                            .getText())
                            .isEqualTo("review|schema|skills|example|hello");
                    assertThat(
                                    pythonSetup
                                            .chat(
                                                    ChatRequest.builder()
                                                            .messages(messages)
                                                            .promptArgs(Map.of("task", "review"))
                                                            .tools(List.of())
                                                            .schemaInstruction("schema")
                                                            .build())
                                            .getText())
                            .isEqualTo("review|schema|example|hello");
                    ChatResult result =
                            pythonSetup.chat(ChatRequest.builder().messages(messages).build());
                    assertThat(result.getText()).isEqualTo(expected);
                    assertThat(result.getModel()).isEqualTo(expected);
                    result =
                            pythonSetup.chat(
                                    ChatRequest.builder()
                                            .messages(messages)
                                            .modelParams(Map.of("model", "override-model"))
                                            .build());
                    assertThat(result.getText()).isEqualTo("override-model");
                    assertThat(result.getModel()).isEqualTo("override-model");
                    assertThat(pythonSetup.getModel()).isEqualTo(expected);
                    assertThat(
                                    pythonSetup
                                            .chat(ChatRequest.builder().messages(messages).build())
                                            .getText())
                            .isEqualTo(expected);
                } finally {
                    pythonSetup.close();
                }
            }
        }
    }

    /** Uses the production OpenAI setup's default resolution and chat delegation. */
    public static class FixtureSetup extends OpenAICompletionsSetup {
        public FixtureSetup(Map<String, Object> arguments, Tool tool) {
            super(new ResourceDescriptor(OpenAICompletionsSetup.class.getName(), arguments), null);
            connection = new ModelNameConnection();
            prompt =
                    Prompt.fromMessages(
                            List.of(ChatMessage.system("{task}"), ChatMessage.user("example")));
            skillDiscoveryPrompt = "skills";
            tools.add(tool);
        }
    }

    /** Returns the model received at the connection boundary without contacting a provider. */
    public static class ModelNameConnection extends BaseChatModelConnection {
        public ModelNameConnection() {
            super(new ResourceDescriptor("fixture", Map.of()), null);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
            String model = (String) modelParams.get("model");
            String text = model;
            if (messages.stream().anyMatch(m -> "schema".equals(m.getText()))) {
                assertThat(tools)
                        .hasSize(
                                messages.stream().anyMatch(m -> "skills".equals(m.getText()))
                                        ? 1
                                        : 0);
                text = messages.stream().map(ChatMessage::getText).collect(Collectors.joining("|"));
            }
            return new ChatResult(ChatMessage.assistant(text), model, null, null, null, null);
        }
    }
}
