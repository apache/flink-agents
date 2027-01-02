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

package org.apache.flink.agenticstreams.plan.chat;

import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.StructuredOutputStrategy;
import org.apache.flink.agenticstreams.api.hooks.ChatCallArguments;
import org.apache.flink.agenticstreams.api.hooks.ChatCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.util.ExceptionUtils;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** A scoped view of an initialized setup. Only the underlying setup owns resources. */
@Internal
public final class HookedChatModelSetup extends BaseChatModelSetup {
    private final String name;
    private final BaseChatModelSetup delegate;
    private final ChatHookChain hooks;
    private final ChatToolResolver resolver;

    public HookedChatModelSetup(
            String name,
            BaseChatModelSetup delegate,
            ChatHookChain hooks,
            ChatToolResolver resolver) {
        super(
                new ResourceDescriptor(
                        HookedChatModelSetup.class.getName(),
                        Map.of("connection", delegate.getConnectionName())),
                delegate.getResourceContext(),
                new WrapperConfiguration(delegate.getConnectionName()));
        this.name = name;
        this.delegate = delegate;
        this.hooks = hooks;
        this.resolver = resolver;
    }

    /** A scoped view must retain the execution restrictions of its underlying setup. */
    public static boolean isPythonChatModel(BaseChatModelSetup setup) {
        if (setup instanceof HookedChatModelSetup) {
            setup = ((HookedChatModelSetup) setup).delegate;
        }
        return setup instanceof PythonChatModelSetup;
    }

    public String getSetupName() {
        return name;
    }

    public BaseChatModelSetup getDelegate() {
        return delegate;
    }

    public ChatHookChain getHooks() {
        return hooks;
    }

    private static final class WrapperConfiguration extends BaseChatModelSetupConfiguration {
        private WrapperConfiguration(String connection) {
            super(Map.of("connection", connection));
        }
    }

    @Override
    public ChatResult chat(ChatRequest input) {
        List<ChatMessage> messages = input.getMessages();
        if (input.getPromptArgs() != null) {
            messages = renderPrompt(messages, input.getPromptArgs());
        }
        List<Tool> explicit = input.getTools();
        Object schema = input.getOutputSchema();
        List<String> names =
                explicit == null
                        ? getToolNames()
                        : explicit.stream().map(Tool::getName).collect(Collectors.toList());
        boolean toolsAllowed = explicit == null || !explicit.isEmpty();
        ChatHookContext context =
                runPre(messages, names, input.getModelParams(), schema, toolsAllowed);
        ChatCallRequest request = context.getRequest();
        ChatCallArguments args = request.getArguments();
        Map<String, Object> effective = modelParams(args.getModelName(), args.getModelParams());
        ChatResult result = context.getResult();
        if (result == null) {
            request = snapshotForPost(request);
            List<Tool> tools;
            try {
                tools =
                        explicit == null
                                ? prepareTools(args.getToolNames())
                                : resolver.resolveExplicit(names, explicit, args.getToolNames());
            } catch (Exception error) {
                ExceptionUtils.rethrow(error);
                throw new AssertionError("Unreachable after rethrowing tool preparation failure");
            }
            result =
                    explicit == null
                            ? callProvider(
                                    args,
                                    tools,
                                    effective,
                                    null,
                                    schema,
                                    input.getSchemaInstruction())
                            : delegate.chat(
                                    ChatRequest.builder()
                                            .messages(args.getMessages())
                                            .promptArgs(null)
                                            .tools(tools)
                                            .modelParams(effective)
                                            .outputSchema(schema)
                                            .schemaInstruction(input.getSchemaInstruction())
                                            .build());
        }
        return runPost(
                request, Objects.requireNonNull(result, "Chat model must return a ChatResult"));
    }

    /** The action journals this decision before it prepares tools on the action thread. */
    public ChatHookContext runPre(
            List<ChatMessage> rendered,
            List<String> names,
            @Nullable Map<String, Object> overrides,
            @Nullable Object schema,
            boolean toolsAllowed) {
        Map<String, Object> params =
                overrides == null ? new LinkedHashMap<>() : new LinkedHashMap<>(overrides);
        Object model = params.remove("model");
        if (model != null && !(model instanceof String)) {
            throw new IllegalArgumentException("model: expected a string");
        }
        ChatCallArguments initial =
                ChatCallArguments.builder(rendered)
                        .setModelName(model == null ? getModel() : (String) model)
                        .setToolNames(names)
                        .setModelParams(params)
                        .build();
        ChatHookContext context =
                hooks.runPre(ChatCallRequest.of(name, initial, schema, toolsAllowed));
        resolver.validateAdditions(
                initial.getToolNames(), context.getRequest().getArguments().getToolNames());
        return context;
    }

    public boolean hasPostHooks() {
        return !hooks.getPostHooks().isEmpty();
    }

    /** Preserve the effective request before a provider can mutate its messages. */
    public ChatCallRequest snapshotForPost(ChatCallRequest request) {
        return hasPostHooks() ? ChatHookChain.snapshot(request) : request;
    }

    public ChatResult runPost(ChatCallRequest request, ChatResult result) {
        return hooks.runPost(request, result);
    }

    public List<Tool> prepareTools(List<String> selected) throws Exception {
        return resolver.prepare(delegate, selected);
    }

    /** Resolve the effective tools for quality checks in the same scope as the call. */
    public List<Tool> resolveSelectedTools(List<String> selected) throws Exception {
        return resolver.resolve(delegate, selected);
    }

    /** Call the underlying setup once, after the application request has been intercepted. */
    public ChatResult callProvider(
            ChatCallArguments args,
            List<Tool> tools,
            Map<String, Object> params,
            @Nullable ChatMessage closing,
            @Nullable Object schema,
            @Nullable String schemaInstruction) {
        List<String> selected = args.getToolNames();
        List<ChatMessage> prepared = new ArrayList<>(args.getMessages());
        if (closing != null) {
            prepared.add(closing);
        }
        if (delegate instanceof PythonChatModelSetup) {
            if (schema != null) {
                throw new UnsupportedOperationException(
                        "An output schema cannot cross the Python setup bridge.");
            }
            return ((PythonChatModelSetup) delegate)
                    .chatWithToolNames(
                            prepared,
                            selected,
                            params,
                            schemaInstruction,
                            resolver.getPythonAdapter());
        }
        return callWithTools(
                delegate, prepared, selected, tools, params, schema, schemaInstruction);
    }

    /** Insert framework instructions using the final selection in the setup's own language. */
    public static ChatResult callWithTools(
            BaseChatModelSetup setup,
            List<ChatMessage> messages,
            List<String> selected,
            List<Tool> tools,
            Map<String, Object> params,
            @Nullable Object schema,
            @Nullable String schemaInstruction) {
        List<ChatMessage> prepared =
                setup.injectSystemInstructions(
                        messages, schemaInstruction, selected.contains(Skills.LOAD_SKILL_TOOL));
        return setup.chat(
                ChatRequest.builder()
                        .messages(prepared)
                        .promptArgs(null)
                        .tools(tools)
                        .modelParams(params)
                        .outputSchema(schema)
                        .build());
    }

    /** Routing judges use the configured setup without starting a hook chain. */
    public ChatResult callForJudge(List<ChatMessage> messages) {
        return delegate.chat(ChatRequest.builder().messages(messages).build());
    }

    /** Native conversion continues the same attempt, without tools or a second pre-hook pass. */
    public ChatResult callForConversion(
            List<ChatMessage> messages,
            @Nullable String modelName,
            Map<String, Object> overrides,
            Object schema) {
        return delegate.chat(
                ChatRequest.builder()
                        .messages(messages)
                        .promptArgs(null)
                        .tools(List.of())
                        .modelParams(modelParams(modelName, overrides))
                        .outputSchema(schema)
                        .build());
    }

    public static Map<String, Object> modelParams(
            @Nullable String modelName, Map<String, Object> modelParams) {
        Map<String, Object> params = ChatHookChain.copyParams(modelParams);
        if (modelName != null) {
            params.put("model", modelName);
        }
        return params;
    }

    @Override
    public void open() {}

    @Override
    public void close() {}

    @Override
    public Map<String, Object> getParameters() {
        return delegate.getParameters();
    }

    @Override
    public void setMetricGroup(FlinkAgentsMetricGroup group) {
        delegate.setMetricGroup(group);
    }

    @Override
    public void recordTokenMetrics(
            FlinkAgentsMetricGroup group, String name, long prompt, long completion) {
        delegate.recordTokenMetrics(group, name, prompt, completion);
    }

    @Override
    public List<ChatMessage> prepareRequestMessages(
            List<ChatMessage> messages, Map<String, Object> args) {
        return delegate.prepareRequestMessages(messages, args);
    }

    @Override
    public List<ChatMessage> renderPrompt(List<ChatMessage> messages, Map<String, Object> args) {
        return delegate.renderPrompt(messages, args);
    }

    @Override
    public boolean willApplyNativeStructuredOutput(Object schema, Map<String, Object> overrides) {
        return delegate.willApplyNativeStructuredOutput(schema, overrides);
    }

    @Override
    public boolean willApplyNativeStructuredOutput(Object schema) {
        return delegate.willApplyNativeStructuredOutput(schema);
    }

    @Override
    public String getConnectionName() {
        return delegate.getConnectionName();
    }

    @Override
    public String getModel() {
        return delegate.getModel();
    }

    @Override
    public Object getPrompt() {
        return delegate.getPrompt();
    }

    @Override
    public List<String> getToolNames() {
        return delegate.getToolNames();
    }

    @Override
    public List<String> getSubagentNames() {
        return delegate.getSubagentNames();
    }

    @Override
    public List<Tool> getTools() {
        return delegate.getTools();
    }

    @Override
    public List<String> getSkills() {
        return delegate.getSkills();
    }

    @Override
    public String getSkillDiscoveryPrompt() {
        return delegate.getSkillDiscoveryPrompt();
    }

    @Override
    public List<String> getAllowedCommands() {
        return delegate.getAllowedCommands();
    }

    @Override
    public List<String> getAllowedScriptDirs() {
        return delegate.getAllowedScriptDirs();
    }

    @Override
    public StructuredOutputStrategy getStructuredOutputStrategy() {
        return delegate.getStructuredOutputStrategy();
    }
}
