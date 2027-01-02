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
package org.apache.flink.agenticstreams.plan.resource.python;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.StructuredOutputStrategy;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import pemja.core.object.PyObject;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.util.Preconditions.checkState;

/**
 * Python-based implementation of ChatModelSetup that bridges Java and Python chat model
 * functionality. This class wraps a Python chat model setup object and provides Java interface
 * compatibility while delegating actual chat operations to the underlying Python implementation.
 */
public class PythonChatModelSetup extends BaseChatModelSetup implements PythonResourceWrapper {
    static final String FROM_JAVA_CHAT_MESSAGE = "python_java_utils.from_java_chat_message";

    // Python binds these names to chat arguments before it validates provider overrides.
    private static final List<String> RESERVED_CHAT_ARGUMENTS =
            List.of("messages", "prompt_args", "tools", "output_schema", "schema_instruction");

    private final PyObject chatModelSetup;
    private final PythonResourceAdapter adapter;
    private boolean closed;

    public PythonChatModelSetup(
            PythonResourceAdapter adapter,
            PyObject chatModelSetup,
            ResourceDescriptor descriptor,
            ResourceContext resourceContext) {
        super(descriptor, resourceContext, new WrapperConfiguration(descriptor));
        this.chatModelSetup = chatModelSetup;
        this.adapter = adapter;
    }

    @Override
    public void open() throws Exception {
        model = (String) adapter.invoke("python_java_utils.get_model_name", chatModelSetup);
        resolveSkillsFromSources();
    }

    @Override
    public List<String> getToolNames() {
        List<?> names =
                (List<?>) adapter.invoke("python_java_utils.get_tool_names", chatModelSetup);
        List<String> result = new ArrayList<>();
        for (Object name : names) {
            result.add((String) name);
        }
        return Collections.unmodifiableList(result);
    }

    @Override
    public ChatResult chat(ChatRequest request) {
        checkState(
                chatModelSetup != null,
                "ChatModelSetup is not initialized. Cannot perform chat operation.");
        if ((request.getTools() != null && !request.getTools().isEmpty())
                || request.getOutputSchema() != null) {
            throw new UnsupportedOperationException(
                    "Explicit non-empty tools or an output schema cannot cross the Python setup bridge.");
        }
        for (String key : RESERVED_CHAT_ARGUMENTS) {
            if (request.getModelParams().containsKey(key)) {
                throw new IllegalArgumentException("Model parameters cannot contain " + key);
            }
        }
        Map<String, Object> kwargs = new HashMap<>(request.getModelParams());
        kwargs.put("prompt_args", request.getPromptArgs());
        if (request.getTools() != null) {
            kwargs.put("tools", List.of());
        }
        if (request.getSchemaInstruction() != null) {
            kwargs.put("schema_instruction", request.getSchemaInstruction());
        }
        try (PythonObjectScope scope = new PythonObjectScope()) {
            List<Object> pythonMessages = new ArrayList<>();
            for (ChatMessage message : request.getMessages()) {
                pythonMessages.add(scope.own(adapter.toPythonChatMessage(message)));
            }
            kwargs.put("messages", pythonMessages);
            return adapter.fromPythonChatResult(
                    scope.own(adapter.callMethod(chatModelSetup, "chat", kwargs)));
        }
    }

    @Override
    public List<ChatMessage> prepareRequestMessages(
            List<ChatMessage> messages, Map<String, Object> promptArgs) {
        return prepare("prepare_request_messages", messages, promptArgs);
    }

    @Override
    public List<ChatMessage> renderPrompt(
            List<ChatMessage> messages, Map<String, Object> promptArgs) {
        return prepare("render_prompt", messages, promptArgs);
    }

    private List<ChatMessage> prepare(
            String method, List<ChatMessage> messages, Map<String, Object> promptArgs) {
        try (PythonObjectScope scope = new PythonObjectScope()) {
            List<Object> pythonMessages = new ArrayList<>();
            for (ChatMessage message : messages) {
                pythonMessages.add(scope.own(adapter.toPythonChatMessage(message)));
            }
            Object prepared =
                    scope.own(
                            adapter.callMethod(
                                    chatModelSetup,
                                    method,
                                    Map.of(
                                            "messages",
                                            pythonMessages,
                                            "prompt_args",
                                            promptArgs == null ? Map.of() : promptArgs)));
            List<ChatMessage> result = new ArrayList<>();
            for (Object message : (List<?>) prepared) {
                result.add(adapter.fromPythonChatMessage(message));
            }
            return result;
        }
    }

    /**
     * Validate that the Python setup accepts a schema-bearing request before the first model call.
     * For supported requests, Java callers can describe the schema in the prompt. The bridge passes
     * the instruction as text and leaves tool resolution to the Python setup.
     *
     * @throws IllegalArgumentException if the strategy is {@link StructuredOutputStrategy#NATIVE}
     *     and the request carries an output schema
     */
    @Override
    public boolean willApplyNativeStructuredOutput(@Nullable Object outputSchema) {
        if (outputSchema == null) {
            return false;
        }
        adapter.callMethod(chatModelSetup, "_validate_structured_output_request", Map.of());
        if (structuredOutputStrategy == StructuredOutputStrategy.NATIVE) {
            throw new IllegalArgumentException(
                    "Structured output strategy NATIVE was requested, but a Python chat model"
                            + " setup reached from Java cannot carry an output schema across the"
                            + " bridge. Use AUTO or PROMPT, or configure structured output on the"
                            + " Python side.");
        }
        return false;
    }

    /** Open tools in the caller's Python scope before scheduling the provider. */
    public void prepareChatTools(List<String> names, PythonResourceAdapter caller) {
        caller.prepareChatTools(chatModelSetup, names);
    }

    /** Keep the setup in its declaring scope but resolve tools in the caller's Python cache. */
    public ChatResult chatWithToolNames(
            List<ChatMessage> messages,
            List<String> names,
            Map<String, Object> params,
            @Nullable String schemaInstruction,
            PythonResourceAdapter caller) {
        return caller.chatWithToolNames(chatModelSetup, messages, names, params, schemaInstruction);
    }

    @Override
    public Object getPythonResource() {
        return chatModelSetup;
    }

    @Override
    public PythonResourceAdapter getPythonResourceAdapter() {
        return adapter;
    }

    @Override
    public void setMetricGroup(FlinkAgentsMetricGroup metricGroup) {
        super.setMetricGroup(metricGroup);
        setPythonResourceMetricGroup(metricGroup);
    }

    @Override
    public Map<String, Object> getParameters() {
        return Map.of();
    }

    @Override
    public void close() throws Exception {
        if (closed || chatModelSetup == null) {
            return;
        }
        closed = true;
        chatModelSetup.close();
    }

    private static final class WrapperConfiguration extends BaseChatModelSetupConfiguration {
        private WrapperConfiguration(ResourceDescriptor descriptor) {
            super(commonArguments(descriptor));
        }

        private static Map<String, Object> commonArguments(ResourceDescriptor descriptor) {
            // The Python setup owns provider options and resolves the effective model.
            Map<String, Object> arguments = new HashMap<>(descriptor.getInitialArguments());
            arguments
                    .keySet()
                    .retainAll(
                            List.of(
                                    CONNECTION.getKey(),
                                    PROMPT.getKey(),
                                    TOOLS.getKey(),
                                    SUBAGENTS.getKey(),
                                    SKILLS.getKey(),
                                    ALLOWED_COMMANDS.getKey(),
                                    ALLOWED_SCRIPT_DIRS.getKey(),
                                    STRUCTURED_OUTPUT_STRATEGY.getKey()));
            return arguments;
        }
    }
}
